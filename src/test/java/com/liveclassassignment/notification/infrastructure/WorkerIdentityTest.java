package com.liveclassassignment.notification.infrastructure;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class WorkerIdentityTest {

    @Test
    @DisplayName("value 는 host:pid#uuid8 형식이며 64자 이내")
    void format_is_host_pid_uniq() {
        WorkerIdentity id = new WorkerIdentity();

        String v = id.value();
        assertThat(v).matches(".+:\\d+#[0-9a-f]{8}");
        assertThat(v.length()).isLessThanOrEqualTo(64);
    }

    @Test
    @DisplayName("이전 결함(ManagementFactory.getName) 의 hostname 중복 흔적 없음")
    void no_at_sign_no_double_hostname() {
        WorkerIdentity id = new WorkerIdentity();

        // 이전 구현은 'pid@hostname' 형식의 RuntimeMXBean.getName() 을 그대로
        // 결합해 'host:pid@host#uniq' 로 hostname 이 중복됐다. 이 회귀를 막는다.
        assertThat(id.value()).doesNotContain("@");
    }

    @Test
    @DisplayName("같은 인스턴스에서 value 는 안정적")
    void value_is_stable() {
        WorkerIdentity id = new WorkerIdentity();
        assertThat(id.value()).isEqualTo(id.value());
    }

    @Test
    @DisplayName("새 인스턴스는 uuid 부분이 달라 서로 구별 가능")
    void distinct_instances_get_distinct_uniq() {
        WorkerIdentity a = new WorkerIdentity();
        WorkerIdentity b = new WorkerIdentity();
        assertThat(a.value()).isNotEqualTo(b.value());
    }
}
