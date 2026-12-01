package io.ecochain.weaver.platform.infrastructure.runtime.pi;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;

import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PiRuntimeDevelopmentConfigurationTest {
    private static final UUID RUNTIME_ID = UUID.fromString("00000000-0000-0000-0000-0000000000a1");

    @Test
    void seedsMissingAdmissionAsOpenUsingAnIdempotentDevelopmentOnlyInsert() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(RUNTIME_ID)))
                .thenReturn(true);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        when(jdbc.query(anyString(), any(RowMapper.class), eq(RUNTIME_ID))).thenReturn(List.of());

        new PiRuntimeDevelopmentConfiguration.PiDevelopmentExecutionBindingInitializer(jdbc, RUNTIME_ID);

        var sql = org.mockito.Mockito.mockingDetails(jdbc).getInvocations().stream()
                .filter(invocation -> invocation.getMethod().getName().equals("update"))
                .map(invocation -> (String) invocation.getArguments()[0])
                .findFirst().orElseThrow();
        assertThat(sql).contains("INSERT INTO runtime_execution_admission")
                .contains("'OPEN'")
                .contains("fencing_token")
                .contains("ON CONFLICT (runtime_id) DO NOTHING")
                .contains("runtime_installed_agent")
                .contains("runtime_installation_job")
                .contains("runtime_catalog_generation");
    }

    @Test
    void failsClosedWhenManagedInstallationStatePreventsAdmissionInitialization() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), eq(RUNTIME_ID)))
                .thenReturn(true, false);
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(0);

        assertThatThrownBy(() ->
                new PiRuntimeDevelopmentConfiguration.PiDevelopmentExecutionBindingInitializer(jdbc, RUNTIME_ID))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("managed installation state exists");
        verify(jdbc).update(org.mockito.ArgumentMatchers.contains("ON CONFLICT (runtime_id) DO NOTHING"),
                eq(RUNTIME_ID), eq(RUNTIME_ID), eq(RUNTIME_ID), eq(RUNTIME_ID));
    }
}
