package net.pilgrim.sigtransim;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonProperty;
import net.pilgrim.sgw.model.TcapComponentType;
import net.pilgrim.sgw.model.TcapMessageType;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Immutable YAML-mapped definition of a SIGTRAN (M3UA/SCCP/TCAP/INAP) simulation scenario.
 */
public record SigtranScenario(
        String name,
        Role role,
        Transport transport,
        String host,
        int port,
        int repeat,
        int concurrency,
        long timeoutMs,
        M3uaConfig m3ua,
        List<Step> init,
        List<Step> traffic
) {
    public enum Role { SERVER, CLIENT }
    public enum Transport { SCTP, TCP }

    public enum M3uaType {
        ASPUP, ASPUP_ACK,
        ASPDN, ASPDN_ACK,
        ASPAC, ASPAC_ACK,
        ASPIA, ASPIA_ACK,
        BEAT, BEAT_ACK,
        NTFY, ERR,
        DATA
    }

    public SigtranScenario {
        if (role == null) role = Role.SERVER;
        if (transport == null) transport = Transport.SCTP;
        if (name == null || name.isBlank()) name = "Unnamed SIGTRAN Scenario";
        if (host == null || host.isBlank()) host = role == Role.SERVER ? "0.0.0.0" : "127.0.0.1";
        if (port < 0 || port > 65535) throw new IllegalArgumentException("Invalid port: " + port);
        if (repeat < 0) throw new IllegalArgumentException("repeat must be >= 0");
        if (concurrency < 1) throw new IllegalArgumentException("concurrency must be >= 1");
        if (timeoutMs <= 0) throw new IllegalArgumentException("timeoutMs must be > 0");
        m3ua = (m3ua != null ? m3ua : M3uaConfig.defaultsFor(role)).resolveFor(role);
        init = init != null ? List.copyOf(init) : List.of();
        traffic = traffic != null ? List.copyOf(traffic) : List.of();
        if (init.isEmpty() && traffic.isEmpty()) {
            throw new IllegalArgumentException("Scenario must define at least one step in 'traffic' or 'init'");
        }
    }

    @JsonCreator
    static SigtranScenario fromYaml(
            @JsonProperty("name") String name,
            @JsonProperty("role") Role role,
            @JsonProperty("transport") Transport transport,
            @JsonProperty("host") String host,
            @JsonProperty("port") Integer port,
            @JsonProperty("repeat") Integer repeat,
            @JsonProperty("concurrency") Integer concurrency,
            @JsonProperty("timeoutMs") Long timeoutMs,
            @JsonProperty("m3ua") M3uaConfig m3ua,
            @JsonProperty("init") List<Step> init,
            @JsonProperty("traffic") List<Step> traffic) {
        Role r = role != null ? role : Role.SERVER;
        return new SigtranScenario(
                name,
                r,
                transport != null ? transport : Transport.SCTP,
                host,
                port != null ? port : 2905,
                repeat != null ? repeat : (r == Role.SERVER ? 0 : 1),
                concurrency != null ? concurrency : 1,
                timeoutMs != null ? timeoutMs : 5_000L,
                m3ua,
                init,
                traffic
        );
    }

    public record M3uaConfig(
            Integer opc,
            Integer dpc,
            Integer si,
            Integer ni,
            Integer mp,
            Integer sls,
            Integer callingSsn,
            Integer calledSsn,
            Boolean autoHandshake,
            Boolean autoBeat
    ) {
        public static M3uaConfig defaultsFor(Role role) {
            return new M3uaConfig(null, null, null, null, null, null, null, null, null, null).resolveFor(role);
        }

        public M3uaConfig resolveFor(Role role) {
            boolean srv = role == Role.SERVER;
            return new M3uaConfig(
                    opc != null ? opc : (srv ? 2 : 1),
                    dpc != null ? dpc : (srv ? 1 : 2),
                    si != null ? si : 3,
                    ni != null ? ni : 2,
                    mp != null ? mp : 0,
                    sls != null ? sls : 0,
                    callingSsn != null ? callingSsn : (srv ? 146 : 147),
                    calledSsn != null ? calledSsn : (srv ? 147 : 146),
                    autoHandshake != null ? autoHandshake : true,
                    autoBeat != null ? autoBeat : true
            );
        }
    }

    public record Step(FrameSpec send, FrameSpec receive, Long delay) {
        public enum Action { SEND, RECEIVE, DELAY }

        public Step {
            int set = (send != null ? 1 : 0) + (receive != null ? 1 : 0) + (delay != null ? 1 : 0);
            if (set != 1) {
                throw new IllegalArgumentException("Each step must specify exactly one of 'send', 'receive', or 'delay'");
            }
            if (delay != null && delay < 0) {
                throw new IllegalArgumentException("delay must be >= 0");
            }
            if (send != null) {
                if (!send.expect().isEmpty() || !send.store().isEmpty()) {
                    throw new IllegalArgumentException("'expect' and 'store' are only allowed on 'receive' steps");
                }
                if (send.m3ua() == M3uaType.DATA && (send.tcap() == null || send.tcap().type() == null)) {
                    throw new IllegalArgumentException("M3UA DATA send step requires a 'tcap' section with 'type'");
                }
            }
        }

        public Action action() {
            if (send != null) return Action.SEND;
            if (receive != null) return Action.RECEIVE;
            return Action.DELAY;
        }

        public FrameSpec frame() {
            return send != null ? send : receive;
        }

        public long delayMs() {
            return delay != null ? delay : 0L;
        }
    }

    public record FrameSpec(
            M3uaType m3ua,
            Integer trafficMode,
            TcapSpec tcap,
            Map<String, Object> expect,
            Map<String, String> store
    ) {
        public FrameSpec {
            if (m3ua == null) m3ua = M3uaType.DATA;
            expect = unmodifiableCopy(expect);
            store = unmodifiableCopy(store);
        }
    }

    public record TcapSpec(
            TcapMessageType type,
            String otid,
            String dtid,
            String applicationContext,
            String abortReason,
            String abortSource,
            List<ComponentSpec> components
    ) {
        public TcapSpec {
            components = components != null ? List.copyOf(components) : List.of();
        }
    }

    public record ComponentSpec(
            TcapComponentType type,
            String invokeId,
            String operation,
            String errorCode,
            String berHex,
            String berBase64,
            Map<String, Object> params
    ) {
        public ComponentSpec {
            if (type == null) type = TcapComponentType.INVOKE;
            if (invokeId == null || invokeId.isBlank()) invokeId = "1";
            params = unmodifiableCopy(params);
        }
    }

    public SigtranScenario withOverrides(String hostOverride,
                                         Integer portOverride,
                                         Transport transportOverride,
                                         Integer repeatOverride,
                                         Long timeoutOverride) {
        return withOverrides(hostOverride, portOverride, transportOverride, repeatOverride, null, timeoutOverride);
    }

    public SigtranScenario withOverrides(String hostOverride,
                                         Integer portOverride,
                                         Transport transportOverride,
                                         Integer repeatOverride,
                                         Integer concurrencyOverride,
                                         Long timeoutOverride) {
        return new SigtranScenario(
                name,
                role,
                transportOverride != null ? transportOverride : transport,
                hostOverride != null ? hostOverride : host,
                portOverride != null ? portOverride : port,
                repeatOverride != null ? repeatOverride : repeat,
                concurrencyOverride != null ? concurrencyOverride : concurrency,
                timeoutOverride != null ? timeoutOverride : timeoutMs,
                m3ua,
                init,
                traffic
        );
    }

    private static <V> Map<String, V> unmodifiableCopy(Map<String, V> raw) {
        if (raw == null || raw.isEmpty()) return Map.of();
        return Collections.unmodifiableMap(new LinkedHashMap<>(raw));
    }
}
