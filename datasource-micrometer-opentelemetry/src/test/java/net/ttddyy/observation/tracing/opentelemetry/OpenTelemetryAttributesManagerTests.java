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

package net.ttddyy.observation.tracing.opentelemetry;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Map;

import net.ttddyy.dsproxy.ExecutionInfo;
import net.ttddyy.dsproxy.StatementType;
import net.ttddyy.observation.tracing.QueryContext;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link OpenTelemetryAttributesManager}.
 */
class OpenTelemetryAttributesManagerTests {

	private final OpenTelemetryAttributesManager manager = new OpenTelemetryAttributesManager(
			new SimpleOpenTelemetryConnectionUrlParser(Map.of()), (query, isBatch, statementType) -> {
				throw new AssertionError("must not analyze");
			});

	@Test
	void emptyStatementBatch() {
		QueryContext queryContext = emptyBatchContext();
		queryContext.setQueryInfoList(new ArrayList<>());

		OpenTelemetryAttributes attributes = this.manager.getAttributes(queryContext);
		assertNoQueryAttributes(attributes);
		assertThat(attributes.getServerAddress()).isEqualTo("myhost");
	}

	@Test
	void nullQueryInfoList() {
		QueryContext queryContext = emptyBatchContext();

		OpenTelemetryAttributes attributes = this.manager.getAttributes(queryContext);
		assertNoQueryAttributes(attributes);
		assertThat(attributes.getServerAddress()).isEqualTo("myhost");
	}

	@Test
	void emptyStatementBatchWithError() {
		QueryContext queryContext = emptyBatchContext();
		queryContext.setQueryInfoList(new ArrayList<>());
		queryContext.getExecutionInfo().setThrowable(new SQLException("boom", "state", 42));

		OpenTelemetryAttributes attributes = this.manager.getAttributes(queryContext);
		assertThat(attributes.getErrorType()).isEqualTo("java.sql.SQLException");
		assertThat(attributes.getResponseStatusCode()).isEqualTo("42");
		assertThat(attributes.getQueryText()).isNull();
	}

	private QueryContext emptyBatchContext() {
		ExecutionInfo executionInfo = new ExecutionInfo();
		executionInfo.setBatch(true);
		executionInfo.setBatchSize(0);
		executionInfo.setStatementType(StatementType.STATEMENT);
		QueryContext queryContext = new QueryContext();
		queryContext.setHost("myhost");
		queryContext.setExecutionInfo(executionInfo);
		return queryContext;
	}

	private void assertNoQueryAttributes(OpenTelemetryAttributes attributes) {
		assertThat(attributes.getQueryText()).isNull();
		assertThat(attributes.getOperationName()).isNull();
		assertThat(attributes.getQuerySummary()).isNull();
		assertThat(attributes.getCollectionName()).isNull();
		assertThat(attributes.getBatchSize()).isNull();
	}

}
