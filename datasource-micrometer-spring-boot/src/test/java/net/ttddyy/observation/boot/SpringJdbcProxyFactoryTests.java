/*
 * Copyright 2026 the original author or authors.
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

package net.ttddyy.observation.boot;

import com.zaxxer.hikari.HikariDataSource;
import net.ttddyy.dsproxy.ConnectionInfo;
import net.ttddyy.dsproxy.proxy.ProxyConfig;
import net.ttddyy.dsproxy.proxy.ProxyJdbcObject;
import net.ttddyy.dsproxy.proxy.SimpleResultSetProxyLogicFactory;
import org.awaitility.Awaitility;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.Advised;
import org.springframework.aop.framework.AopProxyUtils;
import org.springframework.aop.support.AopUtils;
import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.predicate.RuntimeHintsPredicates;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.instrument.classloading.SimpleThrowawayClassLoader;
import org.springframework.util.Assert;

import javax.sql.DataSource;
import java.lang.reflect.Proxy;
import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.notNullValue;
import static org.mockito.Mockito.mock;

/**
 * Tests for {@link SpringJdbcProxyFactory}
 *
 * @author Tadaya Tsuyukubo
 */
class SpringJdbcProxyFactoryTests {

	@Test
	void refresh() {
		// Simulate Spring Cloud refresh behavior. (gh-99)
		// see: ContextRefresher, EnvironmentChangeEvent, ConfigurationPropertiesRebinder
		HikariDataSource hikariDataSource = new HikariDataSource();
		SpringJdbcProxyFactory proxyFactory = new SpringJdbcProxyFactory();
		DataSource dataSource = proxyFactory.createDataSource(hikariDataSource, ProxyConfig.Builder.create().build());

		assertThat(AopUtils.isAopProxy(dataSource)).isTrue();
		assertThat((Object) getTargetObject(dataSource)).isSameAs(hikariDataSource);
	}

	@Test
	void jdbcObjectsAreJdkProxies() {
		SpringJdbcProxyFactory proxyFactory = new SpringJdbcProxyFactory();
		ProxyConfig proxyConfig = ProxyConfig.Builder.create()
			.resultSetProxyLogicFactory(new SimpleResultSetProxyLogicFactory())
			.generatedKeysProxyLogicFactory(new SimpleResultSetProxyLogicFactory())
			.build();
		ConnectionInfo connectionInfo = new ConnectionInfo();
		Connection connection = mock(Connection.class);
		Statement statement = mock(Statement.class);
		PreparedStatement preparedStatement = mock(PreparedStatement.class);
		CallableStatement callableStatement = mock(CallableStatement.class);
		ResultSet resultSet = mock(ResultSet.class);
		ResultSet generatedKeys = mock(ResultSet.class);

		Connection proxyConnection = proxyFactory.createConnection(connection, connectionInfo, proxyConfig);
		List<Object> proxies = List.of(proxyConnection,
				proxyFactory.createStatement(statement, connectionInfo, proxyConnection, proxyConfig),
				proxyFactory.createPreparedStatement(preparedStatement, "SELECT 1", connectionInfo, proxyConnection,
						proxyConfig, false),
				proxyFactory.createCallableStatement(callableStatement, "CALL foo()", connectionInfo, proxyConnection,
						proxyConfig),
				proxyFactory.createResultSet(resultSet, connectionInfo, proxyConfig),
				proxyFactory.createGeneratedKeys(generatedKeys, connectionInfo, proxyConfig));

		assertThat(proxies).allSatisfy((proxy) -> {
			assertThat(Proxy.isProxyClass(proxy.getClass())).isTrue();
			assertThat(AopUtils.isAopProxy(proxy)).isFalse();
		});
		assertThat(proxies).extracting((proxy) -> ((ProxyJdbcObject) proxy).getTarget())
			.containsExactly(connection, statement, preparedStatement, callableStatement, resultSet, generatedKeys);
	}

	// copied from Spring Cloud's "ProxyUtils#getTargetObject" to avoid dependency.
	// https://github.com/spring-cloud/spring-cloud-commons/blob/main/spring-cloud-context/src/main/java/org/springframework/cloud/util/ProxyUtils.java#L33-L47
	public static <T> T getTargetObject(Object candidate) {
		Assert.notNull(candidate, "Candidate must not be null");
		try {
			if (AopUtils.isAopProxy(candidate) && candidate instanceof Advised) {
				Object target = ((Advised) candidate).getTargetSource().getTarget();
				if (target != null) {
					return (T) getTargetObject(target);
				}
			}
		}
		catch (Exception ex) {
			throw new IllegalStateException("Failed to unwrap proxied object", ex);
		}
		return (T) candidate;
	}

	@Test
	void shouldRegisterResourceHints() {
		RuntimeHints hints = new RuntimeHints();
		new SpringJdbcProxyFactory.SpringJdbcProxyFactoryRuntimeHints().registerHints(hints,
				getClass().getClassLoader());
		assertThat(RuntimeHintsPredicates.proxies()
			.forInterfaces(AopProxyUtils.completeJdkProxyInterfaces(ProxyJdbcObject.class, DataSource.class)))
			.accepts(hints);
		assertThat(RuntimeHintsPredicates.proxies().forInterfaces(ProxyJdbcObject.class, Connection.class))
			.accepts(hints);
		assertThat(RuntimeHintsPredicates.proxies().forInterfaces(ProxyJdbcObject.class, Statement.class))
			.accepts(hints);
		assertThat(RuntimeHintsPredicates.proxies().forInterfaces(ProxyJdbcObject.class, PreparedStatement.class))
			.accepts(hints);
		assertThat(RuntimeHintsPredicates.proxies().forInterfaces(ProxyJdbcObject.class, CallableStatement.class))
			.accepts(hints);
		assertThat(RuntimeHintsPredicates.proxies().forInterfaces(ProxyJdbcObject.class, ResultSet.class))
			.accepts(hints);
	}

	@Test
	void differentClassloader() throws Exception {
		SpringJdbcProxyFactory proxyFactory = new SpringJdbcProxyFactory();

		DataSource dataSource = mock(DataSource.class);
		AtomicReference<DataSource> ref = new AtomicReference<>();
		Thread thread = new Thread(() -> {
			ref.set(proxyFactory.createDataSource(dataSource, ProxyConfig.Builder.create().build()));
		});
		thread.setContextClassLoader(new FilteredClassLoader(ProxyJdbcObject.class, DataSource.class));
		thread.start();

		Awaitility.await().untilAtomic(ref, notNullValue());

		DataSource proxy = ref.get();
		assertThat(proxy).isInstanceOfSatisfying(ProxyJdbcObject.class, (jdbcObject) -> {
			assertThat(jdbcObject.getTarget()).isSameAs(dataSource);
		});
	}

}
