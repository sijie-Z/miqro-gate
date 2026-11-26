package com.miqroera.miqrokey.adapters.common;

import com.miqroera.miqrokey.spi.UsageObservation;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;

@DisplayName("TokenUsageParser server tool counters")
class TokenUsageParserTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @DisplayName("sums every numeric usage.server_tool_use counter")
    void sumsServerToolCounters() throws Exception {
        JsonNode usage = objectMapper.readTree("{\"input_tokens\":10,\"output_tokens\":5,"
                + "\"server_tool_use\":{\"web_search_requests\":2,\"web_fetch_requests\":3,\"note\":\"ignored\"}}");

        Optional<UsageObservation> observation = TokenUsageParser.parse(usage);

        assertThat(observation).isPresent();
        assertThat(observation.get().serverToolCalls()).isEqualTo(5L);
    }

    @Test
    @DisplayName("leaves an unreported server_tool_use null instead of zero")
    void absentServerToolUseStaysNull() throws Exception {
        JsonNode usage = objectMapper.readTree("{\"input_tokens\":10,\"output_tokens\":5}");

        Optional<UsageObservation> observation = TokenUsageParser.parse(usage);

        assertThat(observation).isPresent();
        assertThat(observation.get().serverToolCalls()).isNull();
    }

    @Test
    @DisplayName("a usage object carrying only server tool counters is still observed")
    void serverToolCountersAloneAreObserved() throws Exception {
        JsonNode usage = objectMapper.readTree("{\"server_tool_use\":{\"web_search_requests\":1}}");

        Optional<UsageObservation> observation = TokenUsageParser.parse(usage);

        assertThat(observation).isPresent();
        assertThat(observation.get().serverToolCalls()).isEqualTo(1L);
    }
}
