package com.liveclassassignment.notification.infrastructure.sender;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.liveclassassignment.notification.domain.Notification;
import com.liveclassassignment.notification.domain.NotificationChannel;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

class SenderRegistryTest {

    private NotificationSender stub(NotificationChannel ch) {
        return new NotificationSender() {
            @Override public NotificationChannel channel() { return ch; }
            @Override public void send(Notification notification) { /* no-op */ }
        };
    }

    @Test
    @DisplayName("EMAIL/IN_APP 채널별 sender 라우팅")
    void routes_by_channel() {
        NotificationSender email = stub(NotificationChannel.EMAIL);
        NotificationSender inApp = stub(NotificationChannel.IN_APP);
        SenderRegistry registry = new SenderRegistry(List.of(email, inApp));

        assertThat(registry.get(NotificationChannel.EMAIL)).isSameAs(email);
        assertThat(registry.get(NotificationChannel.IN_APP)).isSameAs(inApp);
    }

    @Test
    @DisplayName("동일 채널 sender 2개 등록 — 첫 get() 호출 시 IllegalStateException")
    void duplicate_channel_rejected() {
        NotificationSender a = stub(NotificationChannel.EMAIL);
        NotificationSender b = stub(NotificationChannel.EMAIL);
        SenderRegistry registry = new SenderRegistry(List.of(a, b));

        assertThatThrownBy(() -> registry.get(NotificationChannel.EMAIL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("duplicate");
    }

    @Test
    @DisplayName("어떤 채널의 sender가 없으면 IllegalStateException")
    void missing_channel_rejected() {
        SenderRegistry registry = new SenderRegistry(List.of(stub(NotificationChannel.EMAIL)));

        assertThatThrownBy(() -> registry.get(NotificationChannel.EMAIL))
            .isInstanceOf(IllegalStateException.class)
            .hasMessageContaining("IN_APP");
    }
}
