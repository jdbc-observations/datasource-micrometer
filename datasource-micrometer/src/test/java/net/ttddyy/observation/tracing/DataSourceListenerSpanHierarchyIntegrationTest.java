/*
 * Copyright 2026 the original author or authors.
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

import io.micrometer.observation.Observation;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.tracing.exporter.FinishedSpan;
import io.micrometer.tracing.test.reporter.BuildingBlocks;
import net.ttddyy.dsproxy.support.ProxyDataSourceBuilder;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Integration test for the span hierarchy of {@link DataSourceObservationListener} when
 * the JDBC operations run inside another observation.
 *
 * @author Raphael Vullriede
 */
class DataSourceListenerSpanHierarchyIntegrationTest extends DataSourceListenerIntegrationTestBase {

	@Override
	protected void customizeProxyDataSourceBuilder(ProxyDataSourceBuilder builder) {
		builder.proxyResultSet(); // enable ResultSet observation
		builder.proxyGeneratedKeys(); // enable GeneratedKeys observation
	}

	@Override
	public BiConsumer<BuildingBlocks, Deque<ObservationHandler<? extends Context>>> customizeObservationHandlers() {
		// first-matching handlers, as Spring Boot registers them, so that each JDBC
		// operation has exactly one span
		return (bb, handlers) -> {
			handlers.addFirst(new ResultSetTracingObservationHandler(bb.getTracer()));
			handlers.addFirst(new QueryTracingObservationHandler(bb.getTracer()));
			handlers.addFirst(new ConnectionTracingObservationHandler(bb.getTracer()));
		};
	}

	@Override
	public SampleTestRunnerConsumer yourCode() throws Exception {
		return (bb, meterRegistry) -> {
			Observation.createNotStarted("my.observation", getObservationRegistry()).observeChecked(() -> {
				try (Connection conn = this.proxyDataSource.getConnection()) {
					try (Statement stmt = conn.createStatement()) {
						try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM emp")) {
							rs.next();
						}
					}
					try (PreparedStatement stmt = conn.prepareStatement("INSERT INTO emp (name) VALUES (?)",
							Statement.RETURN_GENERATED_KEYS)) {
						stmt.setString(1, "FOO");
						stmt.executeUpdate();
						try (ResultSet rs = stmt.getGeneratedKeys()) {
							rs.next();
						}
					}
				}
			});

			Map<String, List<FinishedSpan>> spans = bb.getFinishedSpans()
				.stream()
				.collect(Collectors.groupingBy(FinishedSpan::getName));
			assertThat(spans).containsOnlyKeys("my.observation", "connection", "query", "result-set", "generated-keys");
			String connectionSpanId = spans.get("connection").get(0).getSpanId();
			assertThat(spans.get("connection").get(0).getParentId())
				.isEqualTo(spans.get("my.observation").get(0).getSpanId());
			assertThat(spans.get("query")).hasSize(2)
				.extracting(FinishedSpan::getParentId)
				.containsOnly(connectionSpanId);
			assertThat(spans.get("result-set")).extracting(FinishedSpan::getParentId).containsOnly(connectionSpanId);
			assertThat(spans.get("generated-keys")).extracting(FinishedSpan::getParentId)
				.containsOnly(connectionSpanId);
		};
	}

}
