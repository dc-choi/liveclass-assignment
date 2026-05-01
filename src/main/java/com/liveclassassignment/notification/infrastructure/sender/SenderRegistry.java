package com.liveclassassignment.notification.infrastructure.sender;

import com.liveclassassignment.notification.domain.NotificationChannel;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import org.springframework.stereotype.Component;

@Component
public class SenderRegistry {

    private final List<NotificationSender> senders;
    private volatile Map<NotificationChannel, NotificationSender> byChannel;

    public SenderRegistry(List<NotificationSender> senders) {
        this.senders = List.copyOf(senders);
    }

    public NotificationSender get(NotificationChannel channel) {
        NotificationSender s = byChannel().get(channel);
        if (s == null) {
            throw new IllegalStateException("no sender registered for channel: " + channel);
        }
        return s;
    }

    /**
     * lazy 빌드: 컨테이너 시작 시점이 아닌 첫 호출 시점에 채널별 매핑을 구성한다.
     * (테스트에서 mock sender의 channel() stub이 컨텍스트 시작 이후 적용되는 케이스를 지원)
     * 누락/중복 채널 검증은 빌드 시점에 한 번만 수행.
     */
    private Map<NotificationChannel, NotificationSender> byChannel() {
        Map<NotificationChannel, NotificationSender> snapshot = byChannel;
        if (snapshot != null) {
            return snapshot;
        }
        synchronized (this) {
            if (byChannel != null) {
                return byChannel;
            }
            Map<NotificationChannel, NotificationSender> m = new EnumMap<>(NotificationChannel.class);
            for (NotificationSender s : senders) {
                NotificationChannel ch = s.channel();
                if (ch == null) {
                    throw new IllegalStateException("sender " + s.getClass().getName() + " returned null channel");
                }
                NotificationSender prev = m.put(ch, s);
                if (prev != null) {
                    throw new IllegalStateException("duplicate sender registered for channel " + ch);
                }
            }
            for (NotificationChannel ch : NotificationChannel.values()) {
                if (!m.containsKey(ch)) {
                    throw new IllegalStateException("no sender registered for channel: " + ch);
                }
            }
            byChannel = Map.copyOf(m);
            return byChannel;
        }
    }
}
