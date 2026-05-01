package com.liveclassassignment.notification.infrastructure;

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
        // ProcessHandle.current().pid() — 단순 long pid. Java 9+.
        // 이전 ManagementFactory.getRuntimeMXBean().getName() 은 "pid@hostname"
        // 형태라 hostname 이 중복 결합되는 결함이 있었음.
        long pid = ProcessHandle.current().pid();
        String uniq = UUID.randomUUID().toString().substring(0, 8);
        // host:pid#uniq — 동일 호스트의 동일 PID(컨테이너 재시작 등)도 uniq 로 구별
        String raw = host + ":" + pid + "#" + uniq;
        this.value = raw.length() > 64 ? raw.substring(0, 64) : raw;
    }

    public String value() {
        return value;
    }
}
