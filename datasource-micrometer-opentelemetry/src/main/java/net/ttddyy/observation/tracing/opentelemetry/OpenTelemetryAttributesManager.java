/*
 * Copyright 2025 the original author or authors.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package net.ttddyy.observation.tracing.opentelemetry;

import io.micrometer.common.lang.Nullable;
import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.QueryInfo;
import net.ttddyy.dsproxy.StatementType;
import net.ttddyy.observation.tracing.QueryContext;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;

/**
 * Responsible for converting {@link OpenTelemetryAttributes} from {@link QueryContext}.
 *
 * @author Tadaya Tsuyukubo
 * @since 1.3.0
 */
public class OpenTelemetryAttributesManager {

	private static final String CONTEXT_KEY = OpenTelemetryAttributes.class.getName();

	private final OpenTelemetryConnectionUrlParser connectionUrlParser;

	private final OpenTelemetryQueryAnalyzer queryAnalyzer;

	public OpenTelemetryAttributesManager(OpenTelemetryConnectionUrlParser connectionUrlParser,
			OpenTelemetryQueryAnalyzer queryAnalyzer) {
		this.connectionUrlParser = connectionUrlParser;
		this.queryAnalyzer = queryAnalyzer;
	}

	public OpenTelemetryAttributes getOrCreateAttributes(QueryContext context) {
		return context.computeIfAbsent(CONTEXT_KEY, (key) -> getAttributes(context));
	}

	public OpenTelemetryAttributes getAttributes(QueryContext queryContext) {
		ExecutionInfo executionInfo = queryContext.getExecutionInfo();
		UrlParseResult parseResult = parseConnectionUrl(queryContext);

		// Otel considers batch only when batchSize > 1;
		boolean isBatch = executionInfo.isBatch() && executionInfo.getBatchSize() > 1;
		StatementType statementType = executionInfo.getStatementType();
		List<QueryInfo> queryInfoList = queryContext.getQueryInfoList();
		QueryAnalysisResult queryAnalysisResult;
		if (queryInfoList == null || queryInfoList.isEmpty()) {
			// e.g. Statement#executeBatch with no statement added
			queryAnalysisResult = new QueryAnalysisResult();
		}
		else if (isBatch && queryInfoList.size() > 1) {
			// Statement batch with multiple queries
			List<QueryAnalysisResult> results = new ArrayList<>(queryInfoList.size());
			for (QueryInfo queryInfo : queryInfoList) {
				results.add(analyzeQuery(queryInfo.getQuery(), false, statementType));
			}
			queryAnalysisResult = mergeBatchResults(results);
		}
		else {
			String query = queryInfoList.get(0).getQuery();
			queryAnalysisResult = analyzeQuery(query, isBatch, statementType);
		}

		OpenTelemetryAttributes attributes = new OpenTelemetryAttributes();
		attributes.populateFromQueryContext(queryContext);
		attributes.populateFromUrlParseResult(parseResult);
		attributes.populateFromAnalysisResult(queryAnalysisResult);

		if (isBatch) {
			attributes.setBatchSize(Integer.toString(executionInfo.getBatchSize()));
		}

		Throwable error = executionInfo.getThrowable();
		if (error != null) {
			attributes.setErrorType(error.getClass().getName());
			if (error instanceof SQLException) {
				SQLException sqlException = (SQLException) error;
				attributes.setResponseStatusCode(Integer.toString(sqlException.getErrorCode()));
			}
		}

		return attributes;
	}

	protected UrlParseResult parseConnectionUrl(QueryContext context) {
		String url = context.getUrl();
		if (url != null) {
			return this.connectionUrlParser.parse(url);
		}
		return new UrlParseResult();
	}

	protected QueryAnalysisResult analyzeQuery(String query, boolean isBatch, StatementType statementType) {
		return this.queryAnalyzer.analyze(query, isBatch, statementType);
	}

	/**
	 * Merge per-query analysis results of a batch with multiple queries, following the
	 * batch rules of OpenTelemetry Semantic Conventions.
	 * @param results analysis results of the individual queries, analyzed as non-batch
	 * @return merged result
	 */
	protected QueryAnalysisResult mergeBatchResults(List<QueryAnalysisResult> results) {
		QueryAnalysisResult merged = new QueryAnalysisResult();

		Set<String> texts = new LinkedHashSet<>();
		boolean hasOperationName = false;
		for (QueryAnalysisResult result : results) {
			texts.add(result.getQueryText());
			hasOperationName |= result.getOperationName() != null;
		}

		// all texts joined with "; " (identical ones once); none if any is unknown
		if (!texts.contains(null)) {
			merged.setQueryText(String.join("; ", texts));
		}

		// no operation name at all means the analyzer does not provide it
		if (hasOperationName) {
			String operationName = sameValue(results, QueryAnalysisResult::getOperationName);
			merged.setOperationName(operationName != null ? "BATCH " + operationName : "BATCH");
		}

		merged.setCollectionName(sameValue(results, QueryAnalysisResult::getCollectionName));
		merged.setStoredProcedureName(sameValue(results, QueryAnalysisResult::getStoredProcedureName));
		// semconv 1.37 has no batch rule for the summary; keep it only when it is the
		// same
		merged.setQuerySummary(sameValue(results, QueryAnalysisResult::getQuerySummary));
		return merged;
	}

	@Nullable
	private static String sameValue(List<QueryAnalysisResult> results, Function<QueryAnalysisResult, String> getter) {
		String first = getter.apply(results.get(0));
		for (QueryAnalysisResult result : results) {
			if (!Objects.equals(first, getter.apply(result))) {
				return null;
			}
		}
		return first;
	}

}
