package com.liveclassassignment.notification.infrastructure.sender;

import com.liveclassassignment.notification.domain.NotificationChannel;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

@Component
public class SenderRegistry {

    private final Map<NotificationChannel, NotificationSender> byChannel;

    public SenderRegistry(List<NotificationSender> senders) {
        this.byChannel = senders.stream()
            .collect(Collectors.toUnmodifiableMap(
                NotificationSender::channel,
                Function.identity(),
                (a, b) -> {
                    throw new IllegalStateException(
                        "duplicate sender registered for channel " + a.channel());
                }
            ));
        for (NotificationChannel ch : NotificationChannel.values()) {
            if (!byChannel.containsKey(ch)) {
                throw new IllegalStateException("no sender registered for channel: " + ch);
            }
        }
    }

    public NotificationSender get(NotificationChannel channel) {
        return byChannel.get(channel);
    }
}
