package net.pilgrim.sigtransim;

import picocli.CommandLine;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;

import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.Callable;

/**
 * Picocli entrypoint for running YAML-defined SIGTRAN (M3UA/SCCP/TCAP/INAP) scenarios.
 */
@Command(
        name = "sigtran-sim",
        description = "YAML-driven SIGTRAN (M3UA/SCCP/TCAP/INAP-CAMEL) simulator over native SCTP and TCP.",
        mixinStandardHelpOptions = true,
        version = "sigtran-sim 0.1"
)
public final class SigtranSimCli implements Callable<Integer> {

    @Parameters(index = "0", paramLabel = "<scenario.yaml>", description = "Path to YAML scenario file.")
    Path scenarioPath;

    @Option(names = "--host", paramLabel = "<ip>", description = "Override bind/target host.")
    String hostOverride;

    @Option(names = "--port", paramLabel = "<port>", description = "Override bind/target port.")
    Integer portOverride;

    @Option(names = "--transport", paramLabel = "sctp|tcp", description = "Override transport protocol.")
    SigtranScenario.Transport transportOverride;

    @Option(names = "--repeat", paramLabel = "<n>", description = "Number of traffic dialogues (0 = unlimited for server).")
    Integer repeatOverride;

    @Option(names = "--concurrency", paramLabel = "<n>", description = "Max concurrent in-flight client dialogues.")
    Integer concurrencyOverride;

    @Option(names = "--timeout-ms", paramLabel = "<ms>", description = "Per-message receive timeout in ms.")
    Long timeoutOverride;

    public static void main(String[] args) {
        int exitCode = execute(args);
        System.exit(exitCode);
    }

    static int execute(String... args) {
        // Avoid booting Micronaut ApplicationContext here because micronaut-sip's @Context SipNettyServer would bind port 5060.
        return new CommandLine(new SigtranSimCli())
                .setCaseInsensitiveEnumValuesAllowed(true)
                .execute(args);
    }

    @Override
    public Integer call() throws Exception {
        SigtranScenario scenario = ScenarioLoader.load(scenarioPath)
                .withOverrides(hostOverride, portOverride, transportOverride, repeatOverride, concurrencyOverride, timeoutOverride);

        ScenarioRunner.RunResult result;
        if (scenario.role() == SigtranScenario.Role.SERVER) {
            ScenarioRunner.RunningServer server = ScenarioRunner.startServerAsync(scenario);
            Thread hook = new Thread(server::close, "sigtran-sim-shutdown");
            Runtime.getRuntime().addShutdownHook(hook);
            try {
                result = server.await(Long.MAX_VALUE);
            } finally {
                try { Runtime.getRuntime().removeShutdownHook(hook); } catch (IllegalStateException ignored) {}
            }
        } else {
            result = ScenarioRunner.run(scenario);
        }

        printSummary(result);
        return result.isSuccess() ? 0 : 1;
    }

    private static void printSummary(ScenarioRunner.RunResult r) {
        System.out.printf(Locale.ROOT,
                "%n=== SIGTRAN Simulator Summary ===%n"
                        + "Scenario  : %s (%s / %s)%n"
                        + "Completed : %d%n"
                        + "Failed    : %d%n"
                        + "Duration  : %d ms (avg %.2f ms/dialogue)%n"
                        + "Status    : %s%n",
                r.scenarioName(), r.role(), r.transport(),
                r.completedDialogues(), r.failedDialogues(),
                r.totalDurationMs(), r.avgDialogueLatencyMs(),
                r.isSuccess() ? "PASS" : "FAIL");
        for (String err : r.errors()) {
            System.err.println("  - " + err);
        }
    }
}
