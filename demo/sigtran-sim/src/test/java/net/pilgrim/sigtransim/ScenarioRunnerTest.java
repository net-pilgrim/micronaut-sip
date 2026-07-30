package net.pilgrim.sigtransim;

import net.pilgrim.sgw.m3ua.M3uaClient;
import net.pilgrim.sgw.m3ua.M3uaMessage;
import net.pilgrim.sgw.m3ua.M3uaParameter;
import net.pilgrim.sgw.model.TcapMessage;
import net.pilgrim.sgw.model.TcapMessageType;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import picocli.CommandLine;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class ScenarioRunnerTest {

    @Test
    void testScenarioLoaderMapsRecordsAndRejectsInvalidSchema() throws Exception {
        SigtranScenario connect = ScenarioLoader.load(Path.of("scenarios/scp-connect.yaml"));
        assertEquals(SigtranScenario.Role.SERVER, connect.role());
        assertEquals(SigtranScenario.Transport.SCTP, connect.transport());
        assertEquals(2, connect.traffic().size());

        SigtranScenario overridden = connect.withOverrides("127.0.0.1", 12905, SigtranScenario.Transport.TCP, 2, 4, 3000L);
        assertEquals("127.0.0.1", overridden.host());
        assertEquals(12905, overridden.port());
        assertEquals(SigtranScenario.Transport.TCP, overridden.transport());
        assertEquals(2, overridden.repeat());
        assertEquals(4, overridden.concurrency());

        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse(""));
        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse("role: bogus\ntraffic: []"));
        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse("role: server\ntransport: udp\ntraffic:\n  - send: { m3ua: ASPUP }"));
        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse("role: server\ntraffic:\n  - send: { m3ua: UNKNOWN }"));
        // Strict unknown-property rejection
        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse("role: server\ntypoField: 123\ntraffic:\n  - delay: 1"));
        // Reject invalid step specifying two actions
        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse("role: server\ntraffic:\n  - send: { m3ua: BEAT }\n    delay: 10"));
        // Reject invalid TCAP type at load time
        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse("role: server\ntraffic:\n  - receive:\n      m3ua: DATA\n      tcap:\n        type: NOT_A_TCAP_TYPE"));
        // Reject negative repeat
        assertThrows(IllegalArgumentException.class, () -> ScenarioLoader.parse("role: server\nrepeat: -1\ntraffic:\n  - delay: 1"));
    }

    @Test
    void testPicocliParsesCliFlagsAndHelp() {
        SigtranSimCli cli = new SigtranSimCli();
        CommandLine cmd = new CommandLine(cli).setCaseInsensitiveEnumValuesAllowed(true);
        cmd.parseArgs("scenarios/scp-connect.yaml", "--host", "127.0.0.1", "--port", "2906",
                "--transport", "tcp", "--repeat", "5", "--concurrency", "3", "--timeout-ms", "2500");

        assertEquals(Path.of("scenarios/scp-connect.yaml"), cli.scenarioPath);
        assertEquals("127.0.0.1", cli.hostOverride);
        assertEquals(2906, cli.portOverride);
        assertEquals(SigtranScenario.Transport.TCP, cli.transportOverride);
        assertEquals(5, cli.repeatOverride);
        assertEquals(3, cli.concurrencyOverride);
        assertEquals(2500L, cli.timeoutOverride);
        assertEquals(0, SigtranSimCli.execute("--help"));
    }

    @Test
    void testYamlServerAndClientMultiDialogueOverTcp() throws Exception {
        SigtranScenario serverScen = ScenarioLoader.load(Path.of("scenarios/scp-connect.yaml"))
                .withOverrides("127.0.0.1", 0, SigtranScenario.Transport.TCP, 3, 4000L);

        try (ScenarioRunner.RunningServer server = ScenarioRunner.startServerAsync(serverScen)) {
            SigtranScenario clientScen = ScenarioLoader.load(Path.of("scenarios/ssp-initialdp-client.yaml"))
                    .withOverrides("127.0.0.1", server.localPort(), SigtranScenario.Transport.TCP, 3, 4000L);

            ScenarioRunner.RunResult clientResult = ScenarioRunner.run(clientScen);
            ScenarioRunner.RunResult serverResult = server.await(5000);

            assertTrue(clientResult.isSuccess(), "Client errors: " + clientResult.errors());
            assertTrue(serverResult.isSuccess(), "Server errors: " + serverResult.errors());
            assertEquals(3, clientResult.completedDialogues());
            assertEquals(3, serverResult.completedDialogues());
        }
    }

    @Test
    void testConcurrentInterleavedMultiStepDialoguesOverSingleAssociation() throws Exception {
        String serverYaml = """
                name: Multi-step Interleaved SCP
                role: server
                transport: tcp
                host: 127.0.0.1
                port: 0
                repeat: 6
                timeoutMs: 5000
                traffic:
                  - receive:
                      m3ua: DATA
                      tcap:
                        type: TC_BEGIN
                      expect:
                        component.0.operation: initialDP
                      store:
                        clientOtid: tcap.otid
                        sk: component.0.params.serviceKey
                  - delay: 30
                  - send:
                      m3ua: DATA
                      tcap:
                        type: TC_CONTINUE
                        otid: "${seqHex8}"
                        dtid: "${clientOtid}"
                        components:
                          - type: INVOKE
                            invokeId: 1
                            operation: playAnnouncement
                            params:
                              messageId: 101
                              numberOfLoops: 3
                              requestAnnouncementComplete: false
                  - receive:
                      m3ua: DATA
                      tcap:
                        type: TC_CONTINUE
                      expect:
                        tcap.dtid: "${seqHex8}"
                        component.0.operation: specializedResourceReport
                  - send:
                      m3ua: DATA
                      tcap:
                        type: TC_END
                        dtid: "${clientOtid}"
                        components:
                          - type: INVOKE
                            invokeId: 2
                            operation: releaseCall
                            params:
                              cause: 16
                """;

        String clientYaml = """
                name: Multi-step Concurrent SSP
                role: client
                transport: tcp
                host: 127.0.0.1
                port: 0
                repeat: 6
                concurrency: 4
                timeoutMs: 5000
                traffic:
                  - send:
                      m3ua: DATA
                      tcap:
                        type: TC_BEGIN
                        otid: "${seqHex8}"
                        applicationContext: cap-gsmSSF-to-gsmSCF-AC
                        components:
                          - type: INVOKE
                            invokeId: 1
                            operation: initialDP
                            params:
                              serviceKey: "${seq}"
                              calledPartyNumber: "33612345678"
                              callingPartyNumber: "33698765432"
                  - receive:
                      m3ua: DATA
                      tcap:
                        type: TC_CONTINUE
                      expect:
                        tcap.dtid: "${seqHex8}"
                        component.0.operation: playAnnouncement
                        component.0.params.numberOfLoops: 3
                        component.0.params.requestAnnouncementComplete: false
                      store:
                        scpOtid: tcap.otid
                  - send:
                      m3ua: DATA
                      tcap:
                        type: TC_CONTINUE
                        otid: "${seqHex8}"
                        dtid: "${scpOtid}"
                        components:
                          - type: INVOKE
                            invokeId: 2
                            operation: specializedResourceReport
                            berHex: "3000"
                  - receive:
                      m3ua: DATA
                      tcap:
                        type: TC_END
                      expect:
                        tcap.dtid: "${seqHex8}"
                        component.0.operation: releaseCall
                """;

        SigtranScenario serverScen = ScenarioLoader.parse(serverYaml);
        try (ScenarioRunner.RunningServer server = ScenarioRunner.startServerAsync(serverScen)) {
            SigtranScenario clientScen = ScenarioLoader.parse(clientYaml)
                    .withOverrides("127.0.0.1", server.localPort(), SigtranScenario.Transport.TCP, 6, 4, 5000L);

            ScenarioRunner.RunResult clientRes = ScenarioRunner.run(clientScen);
            ScenarioRunner.RunResult serverRes = server.await(5000);

            assertTrue(clientRes.isSuccess(), "Client errors: " + clientRes.errors());
            assertTrue(serverRes.isSuccess(), "Server errors: " + serverRes.errors());
            assertEquals(6, clientRes.completedDialogues());
            assertEquals(6, serverRes.completedDialogues());
        }
    }

    @Test
    void testMultipleClientsShareBoundedServerAndBeatEchoesDataAndIgnoresNtfy() throws Exception {
        SigtranScenario serverScen = ScenarioLoader.load(Path.of("scenarios/scp-connect.yaml"))
                .withOverrides("127.0.0.1", 0, SigtranScenario.Transport.TCP, 2, 4000L);

        try (ScenarioRunner.RunningServer server = ScenarioRunner.startServerAsync(serverScen)) {
            // 1. Raw peer connects first, sends BEAT with Heartbeat Data and NTFY, verifies RFC 4666 echo
            byte[] hbPayload = "hb-payload-42".getBytes(StandardCharsets.UTF_8);
            try (SigtranTransport.Connection raw = SigtranTransport.connect(
                    SigtranScenario.Transport.TCP, "127.0.0.1", server.localPort(), 2000)) {
                raw.send(M3uaMessage.aspUp());
                assertEquals(M3uaMessage.TYPE_ASPUP_ACK, raw.receive(2000).getMessageType());
                raw.send(M3uaMessage.aspActive(1));
                assertEquals(M3uaMessage.TYPE_ASPAC_ACK, raw.receive(2000).getMessageType());

                // Send unsolicited NTFY + BEAT with data while keeping raw socket open
                raw.send(M3uaMessage.notify(1, 3));
                raw.send(M3uaMessage.beat(hbPayload));
                M3uaMessage beatAck = raw.receive(2000);
                assertEquals(M3uaMessage.TYPE_BEAT_ACK, beatAck.getMessageType());
                assertArrayEquals(hbPayload,
                        beatAck.findParameter(M3uaParameter.TAG_HEARTBEAT_DATA).orElseThrow().getValue());

                // 2. While first client is still connected, a second client connects and finishes the 2 dialogues
                SigtranScenario clientScen = ScenarioLoader.load(Path.of("scenarios/ssp-initialdp-client.yaml"))
                        .withOverrides("127.0.0.1", server.localPort(), SigtranScenario.Transport.TCP, 2, 4000L);
                ScenarioRunner.RunResult clientRes = CompletableFuture.supplyAsync(() -> {
                    try { return ScenarioRunner.run(clientScen); }
                    catch (Exception e) { throw new RuntimeException(e); }
                }).get(5, TimeUnit.SECONDS);
                assertTrue(clientRes.isSuccess(), "Client errors: " + clientRes.errors());
            }

            ScenarioRunner.RunResult serverRes = server.await(5000);
            assertTrue(serverRes.isSuccess(), "Server errors: " + serverRes.errors());
            assertEquals(2, serverRes.completedDialogues());
        }
    }

    @Test
    void testExpectationFailureReportedCleanly() throws Exception {
        SigtranScenario serverScen = ScenarioLoader.load(Path.of("scenarios/scp-play-announcement.yaml"))
                .withOverrides("127.0.0.1", 0, SigtranScenario.Transport.TCP, 1, 3000L);

        try (ScenarioRunner.RunningServer server = ScenarioRunner.startServerAsync(serverScen)) {
            SigtranScenario clientScen = ScenarioLoader.load(Path.of("scenarios/ssp-initialdp-client.yaml"))
                    .withOverrides("127.0.0.1", server.localPort(), SigtranScenario.Transport.TCP, 1, 3000L);

            ScenarioRunner.RunResult res = ScenarioRunner.run(clientScen);
            assertFalse(res.isSuccess());
            assertEquals(1, res.failedDialogues());
            assertTrue(res.errors().get(0).contains("component.0.operation"),
                    "Expected operation mismatch error, got: " + res.errors());
        }
    }

    @Test
    void testSgwM3uaClientInteroperatesWithYamlScpServer() throws Exception {
        SigtranScenario serverScen = ScenarioLoader.load(Path.of("scenarios/scp-play-announcement.yaml"))
                .withOverrides("127.0.0.1", 0, SigtranScenario.Transport.TCP, 2, 4000L);

        try (ScenarioRunner.RunningServer server = ScenarioRunner.startServerAsync(serverScen);
             M3uaClient sgwClient = new M3uaClient("127.0.0.1", server.localPort(), M3uaClient.Transport.TCP, 1, 2, 147, 146)) {

            sgwClient.start().get(3, TimeUnit.SECONDS);
            assertEquals(M3uaClient.State.ACTIVE, sgwClient.getState());

            for (int i = 0; i < 2; i++) {
                TcapMessage resp = sgwClient.sendInitialDp(1, "33612345678", "33698765432").get(3, TimeUnit.SECONDS);
                assertEquals(TcapMessageType.TC_CONTINUE, resp.getType());
                assertEquals("playAnnouncement", resp.getComponents().get(0).getOperation());
                assertEquals(101, resp.getComponents().get(0).getParameters().get("messageId"));
            }

            ScenarioRunner.RunResult srvRes = server.await(3000);
            assertTrue(srvRes.isSuccess(), "Server errors: " + srvRes.errors());
            assertEquals(2, srvRes.completedDialogues());
        }
    }

    @Test
    void testYamlServerAndClientDialogueOverNativeSctp() throws Exception {
        Assumptions.assumeTrue(SigtranTransport.isNativeSctpSupported(), "Native SCTP unavailable in this runtime");

        SigtranScenario serverScen = ScenarioLoader.load(Path.of("scenarios/scp-connect.yaml"))
                .withOverrides("127.0.0.1", 0, SigtranScenario.Transport.SCTP, 2, 4000L);

        try (ScenarioRunner.RunningServer server = ScenarioRunner.startServerAsync(serverScen)) {
            SigtranScenario clientScen = ScenarioLoader.load(Path.of("scenarios/ssp-initialdp-client.yaml"))
                    .withOverrides("127.0.0.1", server.localPort(), SigtranScenario.Transport.SCTP, 2, 4000L);

            ScenarioRunner.RunResult clientResult = ScenarioRunner.run(clientScen);
            ScenarioRunner.RunResult serverResult = server.await(5000);

            assertTrue(clientResult.isSuccess(), "Client errors: " + clientResult.errors());
            assertTrue(serverResult.isSuccess(), "Server errors: " + serverResult.errors());
            assertEquals(2, clientResult.completedDialogues());
            assertEquals(2, serverResult.completedDialogues());
        }
    }
}
