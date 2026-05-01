package com.liveclassassignment.notification.infrastructure;

import java.lang.management.ManagementFactory;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.util.UUID;
import org.springframework.stereotype.Component;

@Component
public class WorkerIdentity {

    private final String value;

    public WorkerIdentity() {
        String host;
        try {
            host = InetAddress.getLocalHost().getHostName();
        } catch (UnknownHostException e) {
            host = "unknown";
        }
        String pid = ManagementFactory.getRuntimeMXBean().getName();
        String uniq = UUID.randomUUID().toString().substring(0, 8);
        // host:pid#uniq — 동일 호스트에서 동일 PID(컨테이너 재시작 등)도 구별
        String raw = host + ":" + pid + "#" + uniq;
        this.value = raw.length() > 64 ? raw.substring(0, 64) : raw;
    }

    public String value() {
        return value;
    }
}
