/*
 * Copyright 2022-2025 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.ttddyy.observation.tracing;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import javax.sql.DataSource;

import io.micrometer.common.lang.Nullable;
import io.micrometer.common.util.internal.logging.InternalLogger;
import io.micrometer.common.util.internal.logging.InternalLoggerFactory;
import io.micrometer.observation.Observation;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.ObservationConvention;
import io.micrometer.observation.ObservationRegistry;
import net.ttddyy.dsproxy.ConnectionInfo;
import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.listener.MethodExecutionContext;
import net.ttddyy.dsproxy.listener.MethodExecutionListener;
import net.ttddyy.dsproxy.listener.QueryExecutionListener;
import net.ttddyy.dsproxy.proxy.ProxyJdbcObject;
import net.ttddyy.observation.tracing.ConnectionAttributesManager.ConnectionAttributes;
import net.ttddyy.observation.tracing.ConnectionAttributesManager.ResultSetAttributes;
import net.ttddyy.observation.tracing.JdbcObservationDocumentation.JdbcEvents;

/**
 * Datasource-proxy listener implementation for JDBC observation.
 *
 * @author Tadaya Tsuyukubo
 */
public class DataSourceObservationListener implements QueryExecutionListener, MethodExecutionListener {

	private static final InternalLogger logger = InternalLoggerFactory.getInstance(DataSourceObservationListener.class);

	private static final Set<String> METHODS_TO_IGNORE = new HashSet<>(Arrays.asList(
			// java.lang.Object methods
			"toString", "equals", "hashCode",
			// java.sql.Wrapper methods
			"unwrap", "isWrapperFor",
			// datasource-proxy methods
			"getTarget", "getProxyConfig", "getDataSourceName"));

	private final Supplier<ObservationRegistry> observationRegistrySupplier;

	private ConnectionAttributesManager connectionAttributesManager = new DefaultConnectionAttributesManager();

	private ConnectionObservationConvention connectionObservationConvention = new ConnectionObservationConvention() {
	};

	private QueryObservationConvention queryObservationConvention = new QueryObservationConvention() {
	};

	private ResultSetObservationConvention resultSetObservationConvention = new ResultSetObservationConvention() {
	};

	private GeneratedKeysObservationConvention generatedKeysObservationConvention = new GeneratedKeysObservationConvention() {
	};

	private QueryParametersSpanTagProvider queryParametersSpanTagProvider = new DefaultQueryParametersSpanTagProvider();

	/**
	 * Whether to tag query parameter values.
	 */
	private boolean includeParameterValues;

	/**
	 * Whether to record ResultSet operations.
	 */
	private boolean includeResultSetOperations = true;

	/**
	 * A set of {@link JdbcObservationDocumentation} types to observe. For observation
	 * types not included in this set, no-op {@link Observation} will be used.
	 * <p>
	 * Default value includes all {@link JdbcObservationDocumentation} types.
	 */
	private Set<JdbcObservationDocumentation> supportedTypes = new HashSet<>(
			Arrays.asList(JdbcObservationDocumentation.values()));

	private JdbcConnectionInfoExtractor jdbcConnectionInfoExtractor = new DefaultJdbcConnectionInfoExtractor();

	public DataSourceObservationListener(ObservationRegistry observationRegistry) {
		this(() -> observationRegistry);
	}

	// This constructor takes a supplier to lazily resolve the observation registry.
	// This is purely a workaround to break a circular reference for spring boot usage.
	// The circular reference happens when the `MeterRegistryPostProcessor` creates
	// `MeterBinder` when `MeterRegistry` is created. If this circular reference is
	// solved in Spring Boot, there is no need to use supplier for the observation
	// registry.
	public DataSourceObservationListener(Supplier<ObservationRegistry> observationRegistry) {
		this.observationRegistrySupplier = observationRegistry;
	}

	@Override
	public void beforeQuery(ExecutionInfo executionInfo, List<QueryInfo> queryInfoList) {
		startQueryObservation(executionInfo, queryInfoList);
	}

	@Override
	public void afterQuery(ExecutionInfo executionInfo, List<QueryInfo> queryInfoList) {
		stopQueryObservation(executionInfo);
	}

	private void startQueryObservation(ExecutionInfo executionInfo, List<QueryInfo> queryInfoList) {
		QueryContext queryContext = new QueryContext();
		executionInfo.addCustomValue(QueryContext.class.getName(), queryContext);
		ConnectionAttributes connectionAttributes = populateFromConnectionAttributes(queryContext,
				executionInfo.getConnectionId());
		populateQueryContext(executionInfo, queryInfoList, queryContext);

		Observation observation = createAndStartChildObservation(connectionAttributes,
				JdbcObservationDocumentation.QUERY, queryContext, this.queryObservationConvention);

		if (logger.isDebugEnabled()) {
			logger.debug("Created a new child observation before query [" + observation + "]");
		}

		executionInfo.addCustomValue(Observation.Scope.class.getName(),
				openScope(JdbcObservationDocumentation.QUERY, observation));
	}

	private Observation createAndStartObservation(JdbcObservationDocumentation observationType,
			DataSourceBaseContext context, ObservationConvention<? extends Context> observationConvention) {
		if (this.supportedTypes.contains(observationType)) {
			return observationType.observation(this.observationRegistrySupplier.get(), () -> context)
				.observationConvention(observationConvention)
				.start();
		}
		return Observation.NOOP;
	}

	/**
	 * Open a scope only for supported types.
	 * <p>
	 * This is a workaround for Micrometer before 1.16, where the scope opened by
	 * {@link Observation#NOOP} becomes current and hides the caller's observation. Since
	 * 1.16, it returns {@link Observation.Scope#NOOP}. Once 1.16 is the minimum supported
	 * version, replace this method with a plain {@code observation.openScope()}.
	 */
	private Observation.Scope openScope(JdbcObservationDocumentation observationType, Observation observation) {
		return this.supportedTypes.contains(observationType) ? observation.openScope() : Observation.Scope.NOOP;
	}

	/**
	 * Start an observation for an operation on the connection while the connection
	 * observation is in scope. Tracing handlers prefer the current span over the span of
	 * the parent observation, so without the scope the span would not be a child of the
	 * connection span. The scope also determines the parent observation: the connection,
	 * or the caller's observation when {@code CONNECTION} is not supported.
	 */
	private Observation createAndStartChildObservation(@Nullable ConnectionAttributes connectionAttributes,
			JdbcObservationDocumentation observationType, DataSourceBaseContext context,
			ObservationConvention<? extends Context> observationConvention) {
		Observation connectionObservation = connectionAttributes != null ? connectionAttributes.observation : null;
		// the type check keeps handlers from seeing a connection scope for a NOOP
		// observation
		if (connectionObservation == null || !this.supportedTypes.contains(observationType)) {
			return createAndStartObservation(observationType, context, observationConvention);
		}
		try (Observation.Scope scope = openScope(JdbcObservationDocumentation.CONNECTION, connectionObservation)) {
			return createAndStartObservation(observationType, context, observationConvention);
		}
	}

	private void populateQueryContext(ExecutionInfo executionInfo, List<QueryInfo> queryInfoList,
			QueryContext context) {
		context.setExecutionInfo(executionInfo);
		context.setQueryInfoList(queryInfoList);
		for (QueryInfo queryInfo : queryInfoList) {
			context.getQueries().add(queryInfo.getQuery());
			if (this.includeParameterValues) {
				String params = this.queryParametersSpanTagProvider.getParameters(executionInfo, queryInfoList);
				context.getParams().add(params);
			}
		}
		context.setDataSourceName(executionInfo.getDataSourceName());
	}

	@Nullable
	private ConnectionAttributes populateFromConnectionAttributes(DataSourceBaseContext context, String connectionId) {
		ConnectionAttributes connectionAttributes = this.connectionAttributesManager.get(connectionId);
		if (connectionAttributes != null) {
			String dataSourceName = connectionAttributes.connectionInfo.getDataSourceName();
			context.setUrl(connectionAttributes.url);
			context.setHost(connectionAttributes.host);
			context.setPort(connectionAttributes.port);
			context.setRemoteServiceName(dataSourceName);
			context.setDataSourceName(dataSourceName);
			context.setDataSource(connectionAttributes.dataSource);
		}
		return connectionAttributes;
	}

	private void stopQueryObservation(ExecutionInfo executionInfo) {
		String methodName = executionInfo.getMethod().getName();
		boolean hasAffectedRowCount = executionInfo.getThrowable() == null
				&& ("executeUpdate".equals(methodName) || "executeLargeUpdate".equals(methodName)
						|| "executeBatch".equals(methodName) || "executeLargeBatch".equals(methodName));
		Observation.Scope scopeToUse = executionInfo.getCustomValue(Observation.Scope.class.getName(),
				Observation.Scope.class);
		if (scopeToUse == null) {
			return;
		}
		Observation observation = scopeToUse.getCurrentObservation();
		try (Observation.Scope scope = scopeToUse) {
			if (logger.isDebugEnabled()) {
				logger.debug("Continued the child observation in after query [" + observation + "]");
			}
			if (hasAffectedRowCount) {
				String affectedRowCount;
				Object result = executionInfo.getResult();
				if ("executeUpdate".equals(methodName) || "executeLargeUpdate".equals(methodName)) {
					affectedRowCount = String.valueOf(result);
				}
				else if ("executeBatch".equals(methodName)) {
					affectedRowCount = Arrays.toString((int[]) result);
				}
				else {
					affectedRowCount = Arrays.toString((long[]) result);
				}
				QueryContext queryContext = executionInfo.getCustomValue(QueryContext.class.getName(),
						QueryContext.class);
				queryContext.setAffectedRowCount(affectedRowCount);
			}
		}
		finally {
			stopObservation(observation, executionInfo.getThrowable());
		}
	}

	@Override
	public void beforeMethod(MethodExecutionContext executionContext) {
		String methodName = executionContext.getMethod().getName();
		if (METHODS_TO_IGNORE.contains(methodName)) {
			return;
		}
		Object target = executionContext.getTarget();
		if (target instanceof DataSource && "getConnection".equals(methodName)) {
			handleGetConnectionBefore(executionContext);
		}
	}

	@Override
	public void afterMethod(MethodExecutionContext executionContext) {
		String methodName = executionContext.getMethod().getName();
		if (METHODS_TO_IGNORE.contains(methodName)) {
			return;
		}
		Object target = executionContext.getTarget();
		if (target instanceof DataSource && "getConnection".equals(methodName)) {
			handleGetConnectionAfter(executionContext);
		}
		else if (target instanceof Connection) {
			if ("close".equals(methodName)) {
				handleConnectionClose(executionContext);
			}
			else if ("commit".equals(methodName)) {
				handleConnectionCommit(executionContext);
			}
			else if ("rollback".equals(methodName)) {
				handleConnectionRollback(executionContext);
			}
		}
		else if (target instanceof Statement) {
			if ("close".equals(methodName)) {
				handleStatementClose(executionContext);
			}
			else if ("getGeneratedKeys".equals(methodName) && executionContext.getResult() instanceof ResultSet) {
				String connectionId = executionContext.getConnectionInfo().getConnectionId();
				ConnectionAttributes connectionAttributes = this.connectionAttributesManager.get(connectionId);
				if (connectionAttributes != null) {
					ResultSet resultSet = (ResultSet) executionContext.getResult();
					// result could be a proxy, unwrap it.
					if (resultSet instanceof ProxyJdbcObject) {
						resultSet = (ResultSet) ((ProxyJdbcObject) resultSet).getTarget();
					}
					connectionAttributes.resultSetAttributesManager.addGeneratedKeys(resultSet);
				}
			}
		}
		else if (target instanceof ResultSet) {
			handleResultSet(executionContext);
		}
	}

	private void handleGetConnectionBefore(MethodExecutionContext executionContext) {
		ConnectionContext connectionContext = new ConnectionContext();
		connectionContext.setDataSourceName(executionContext.getProxyConfig().getDataSourceName());
		executionContext.addCustomValue(ConnectionContext.class.getName(), connectionContext);
		Observation observation = createAndStartObservation(JdbcObservationDocumentation.CONNECTION, connectionContext,
				this.connectionObservationConvention);
		executionContext.addCustomValue(Observation.Scope.class.getName(),
				openScope(JdbcObservationDocumentation.CONNECTION, observation));
	}

	private void handleGetConnectionAfter(MethodExecutionContext executionContext) {
		DataSource dataSource = (DataSource) executionContext.getTarget();
		Connection connection = (Connection) executionContext.getResult();
		Observation.Scope scopeToUse = executionContext.getCustomValue(Observation.Scope.class.getName(),
				Observation.Scope.class);
		ConnectionContext connectionContext = executionContext.getCustomValue(ConnectionContext.class.getName(),
				ConnectionContext.class);

		if (connection == null) {
			// Logic when getConnection failed.
			// Populate the context with available info. (see gh-44)
			connectionContext.setDataSource(dataSource);
			// Handle closing the observation.
			// For normal case, observation is stopped when connection is closed.
			// see "handleConnectionClose()".
			if (scopeToUse != null) {
				Observation observation = scopeToUse.getCurrentObservation();
				try {
					scopeToUse.close();
				}
				finally {
					stopObservation(observation, executionContext.getThrown());
				}
			}
		}
		else {
			ConnectionInfo connectionInfo = executionContext.getConnectionInfo();
			ConnectionAttributes connectionAttributes = new ConnectionAttributes();
			connectionAttributes.connectionInfo = connectionInfo;
			connectionAttributes.observation = scopeToUse.getCurrentObservation();
			connectionAttributes.dataSource = dataSource;
			populateFromConnection(connectionAttributes, connection);

			String connectionId = connectionInfo.getConnectionId();
			this.connectionAttributesManager.put(connectionId, connectionAttributes);
			populateFromConnectionAttributes(connectionContext, connectionId);

			if (scopeToUse != null) {
				// When "getConnection" was successful, a connection is acquired.
				scopeToUse.getCurrentObservation().event(JdbcEvents.CONNECTION_ACQUIRED);
				// Immediately close the scope to reduce the time it stays open. (gh-82)
				scopeToUse.close();
			}
		}
	}

	private void handleConnectionClose(MethodExecutionContext executionContext) {
		String connectionId = executionContext.getConnectionInfo().getConnectionId();
		ConnectionAttributes connectionAttributes = this.connectionAttributesManager.remove(connectionId);
		if (connectionAttributes == null) {
			return;
		}

		// In case, Statement/ResultSet were not closed, close associated observation here
		Set<ResultSetAttributes> resultSetAttributes = connectionAttributes.resultSetAttributesManager.removeAll();
		for (ResultSetAttributes resultSetAttribute : resultSetAttributes) {
			stopResultSetObservation(resultSetAttribute.scope, executionContext.getThrown());
		}

		// Stop connection observation
		Observation connectionOb = connectionAttributes.observation;
		if (connectionOb == null) {
			return;
		}
		stopObservation(connectionOb, executionContext.getThrown());
	}

	private void stopObservation(Observation observation, @Nullable Throwable throwable) {
		if (throwable != null) {
			observation.error(throwable);
		}
		observation.stop();
	}

	private void handleConnectionCommit(MethodExecutionContext executionContext) {
		String connectionId = executionContext.getConnectionInfo().getConnectionId();
		ConnectionAttributes connectionAttributes = this.connectionAttributesManager.get(connectionId);
		if (connectionAttributes == null) {
			return;
		}
		Observation connectionOb = connectionAttributes.observation;
		if (connectionOb == null) {
			return;
		}
		connectionOb.event(JdbcEvents.CONNECTION_COMMIT);
	}

	private void handleConnectionRollback(MethodExecutionContext executionContext) {
		String connectionId = executionContext.getConnectionInfo().getConnectionId();
		ConnectionAttributes connectionAttributes = this.connectionAttributesManager.get(connectionId);
		if (connectionAttributes == null) {
			return;
		}
		Observation connectionOb = connectionAttributes.observation;
		if (connectionOb == null) {
			return;
		}
		connectionOb.event(JdbcEvents.CONNECTION_ROLLBACK);
	}

	private void handleResultSet(MethodExecutionContext executionContext) {
		String connectionId = executionContext.getConnectionInfo().getConnectionId();
		ConnectionAttributes connectionAttributes = this.connectionAttributesManager.get(connectionId);
		if (connectionAttributes == null) {
			return;
		}

		String methodName = executionContext.getMethod().getName();
		boolean isClose = "close".equals(methodName);

		ResultSet resultSet = (ResultSet) executionContext.getTarget();
		ResultSetAttributes resultSetAttributes = connectionAttributes.resultSetAttributesManager
			.getByResultSet(resultSet);

		// "close" could be called multiple times. When this is a second close, do not
		// start ob.
		boolean createResultSetAttributes = (resultSetAttributes == null) && !isClose;
		if (createResultSetAttributes) {
			boolean isGeneratedKey = connectionAttributes.resultSetAttributesManager.isGeneratedKeys(resultSet);
			resultSetAttributes = createResultSetAttributesAndStartObservation(executionContext, isGeneratedKey);

			Statement statement = null;
			try {
				// retrieve statement and associate it with ResultSet. It is used to
				// close associated ResultSets when Statement is closed without
				// closing ResultSets. See "handleStatementClose()".
				statement = resultSet.getStatement();
			}
			catch (SQLException exception) {
				// ignore
			}

			connectionAttributes.resultSetAttributesManager.add(resultSet, statement, resultSetAttributes);
		}

		if (resultSetAttributes != null && this.includeResultSetOperations) {
			ResultSetOperation operation = new ResultSetOperation(executionContext.getMethod(),
					executionContext.getMethodArgs(), executionContext.getResult(), executionContext.getThrown());
			resultSetAttributes.context.addOperation(operation);
		}

		if (isClose) {
			connectionAttributes.resultSetAttributesManager.removeByResultSet(resultSet);
			if (resultSetAttributes != null) {
				stopResultSetObservation(resultSetAttributes.scope, executionContext.getThrown());
			}
		}
		else if ("next".equals(methodName)) {
			boolean hasNext = Boolean.TRUE.equals(executionContext.getResult());
			if (hasNext) {
				resultSetAttributes.context.incrementCount();
			}
		}
	}

	private ResultSetAttributes createResultSetAttributesAndStartObservation(MethodExecutionContext executionContext,
			boolean isGeneratedKeys) {
		// new ResultSet observation
		ResultSetContext resultSetContext = new ResultSetContext();
		ConnectionAttributes connectionAttributes = populateFromConnectionAttributes(resultSetContext,
				executionContext.getConnectionInfo().getConnectionId());
		JdbcObservationDocumentation observationType = isGeneratedKeys ? JdbcObservationDocumentation.GENERATED_KEYS
				: JdbcObservationDocumentation.RESULT_SET;
		Observation observation = createAndStartChildObservation(connectionAttributes, observationType,
				resultSetContext,
				isGeneratedKeys ? this.generatedKeysObservationConvention : this.resultSetObservationConvention);

		if (logger.isDebugEnabled()) {
			logger.debug("Created a new result-set observation [" + observation + "]");
		}

		ResultSetAttributes resultSetAttributes = new ResultSetAttributes();
		resultSetAttributes.scope = openScope(observationType, observation);
		resultSetAttributes.context = resultSetContext;
		return resultSetAttributes;
	}

	/**
	 * This attempts to get the ip and port from the JDBC URL. Ex. localhost and 5555 from
	 * {@code
	 * jdbc:mysql://localhost:5555/mydatabase}. Taken from Spring Cloud Sleuth.
	 */
	private void populateFromConnection(ConnectionAttributes attributes, Connection connection) {
		JdbcConnectionInfoExtractor.JdbcConnectionInfo info = this.jdbcConnectionInfoExtractor
			.extract(attributes.dataSource, connection);
		attributes.url = info.getUrl();
		if (info.getUrl() != null) {
			attributes.host = info.getHost();
			attributes.port = info.getPort();
		}
	}

	private void handleStatementClose(MethodExecutionContext executionContext) {
		String connectionId = executionContext.getConnectionInfo().getConnectionId();
		ConnectionAttributes connectionAttributes = this.connectionAttributesManager.get(connectionId);
		if (connectionAttributes == null) {
			return;
		}

		// The proper step is close ResultSet, then close Statement. However, JDBC API
		// allows to close Statement without ResultSet. In such case, ResultSet should be
		// closed. If it happens, here makes sure all associated ResultSet observations
		// get stopped.
		Statement statement = (Statement) executionContext.getTarget();
		Set<ResultSetAttributes> resultSetAttributes = connectionAttributes.resultSetAttributesManager
			.removeByStatement(statement);
		for (ResultSetAttributes resultSetAttribute : resultSetAttributes) {
			stopResultSetObservation(resultSetAttribute.scope, executionContext.getThrown());
		}
	}

	private void stopResultSetObservation(@Nullable Observation.Scope scopeToUse, @Nullable Throwable throwable) {
		if (scopeToUse == null) {
			return;
		}
		try {
			scopeToUse.close();
		}
		finally {
			stopObservation(scopeToUse.getCurrentObservation(), throwable);
		}
	}

	public void setConnectionAttributesManager(ConnectionAttributesManager connectionAttributesManager) {
		this.connectionAttributesManager = connectionAttributesManager;
	}

	public void setConnectionObservationConvention(ConnectionObservationConvention connectionObservationConvention) {
		this.connectionObservationConvention = connectionObservationConvention;
	}

	public void setQueryObservationConvention(QueryObservationConvention queryObservationConvention) {
		this.queryObservationConvention = queryObservationConvention;
	}

	public void setResultSetObservationConvention(ResultSetObservationConvention resultSetObservationConvention) {
		this.resultSetObservationConvention = resultSetObservationConvention;
	}

	public void setGeneratedKeysObservationConvention(
			GeneratedKeysObservationConvention generatedKeysObservationConvention) {
		this.generatedKeysObservationConvention = generatedKeysObservationConvention;
	}

	public void setQueryParametersSpanTagProvider(QueryParametersSpanTagProvider queryParametersSpanTagProvider) {
		this.queryParametersSpanTagProvider = queryParametersSpanTagProvider;
	}

	public void setIncludeParameterValues(boolean includeParameterValues) {
		this.includeParameterValues = includeParameterValues;
	}

	public void setSupportedTypes(Set<JdbcObservationDocumentation> supportedTypes) {
		this.supportedTypes = supportedTypes;
	}

	/**
	 * Whether to populate {@link ResultSetOperation}.
	 * @param includeResultSetOperations set to {@code false} to disable recording
	 * ResultSet operations.
	 * @since 1.1.2
	 */
	public void setIncludeResultSetOperations(boolean includeResultSetOperations) {
		this.includeResultSetOperations = includeResultSetOperations;
	}

	/**
	 * @param jdbcConnectionInfoExtractor
	 * @since 1.4.1
	 */
	public void setJdbcConnectionInfoExtractor(JdbcConnectionInfoExtractor jdbcConnectionInfoExtractor) {
		this.jdbcConnectionInfoExtractor = jdbcConnectionInfoExtractor;
	}

}
