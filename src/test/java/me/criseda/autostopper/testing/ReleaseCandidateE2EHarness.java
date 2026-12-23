package me.criseda.autostopper.testing;

import me.criseda.autostopper.testing.SystemTestSupport.CommandResult;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static me.criseda.autostopper.testing.SystemTestSupport.deleteRecursively;
import static me.criseda.autostopper.testing.SystemTestSupport.requireSuccess;
import static me.criseda.autostopper.testing.SystemTestSupport.runCommand;
import static me.criseda.autostopper.testing.SystemTestSupport.sha256;

/** Runs the exact packaged candidate through a real Docker, Compose, Velocity, and Minecraft stack. */
public final class ReleaseCandidateE2EHarness {
    private static final Duration GLOBAL_TIMEOUT = Duration.ofMinutes(25);
    private static final Duration COMMAND_TIMEOUT = Duration.ofSeconds(45);
    private static final Duration IMAGE_TIMEOUT = Duration.ofMinutes(10);
    private static final Duration SERVER_FILES_TIMEOUT = Duration.ofMinutes(3);
    private static final Duration PROXY_STARTUP_TIMEOUT = Duration.ofMinutes(4);
    private static final Duration CLIENT_TIMEOUT = Duration.ofMinutes(4);
    private static final Duration IDLE_STOP_TIMEOUT = Duration.ofSeconds(100);
    private static final Duration RETRY_STOP_TIMEOUT = Duration.ofSeconds(90);
    private static final Duration POLL_INTERVAL = Duration.ofMillis(750);
    private static final String VELOCITY_IMAGE = "itzg/mc-proxy:2026.8.0-java25";
    private static final String PINNED_VELOCITY_VERSION = "4.4.1";
    private static final String PINNED_VELOCITY_BUILD = "1";
    private static final String BACKEND_IMAGE = "itzg/minecraft-server:java21";
    /** Must equal the server pinned in the Compose fixture; {@link #requireFixture} checks both. */
    private static final String MINECRAFT_VERSION = "1.21.4";
    private static final String PURPUR_BUILD = "2416";
    private static final String SERVER_FILES_IMAGE =
            "autostopper-release-candidate-server-files:" + MINECRAFT_VERSION + "-" + PURPUR_BUILD;
    /** Must equal the socket proxy pinned in the examples; {@link #requireFixture} checks it. */
    private static final String SOCKET_PROXY_IMAGE = "wollomatic/socket-proxy:1.13.1"
            + "@sha256:3935b709275e4ec35d6ed5a5c4a1f0d01ed31eec5e7234efc3357ecd47689002";
    private static final String SIDECAR_ENDPOINT_LOG =
            "endpoint auto: tcp://autostopper-docker:2375 (socket-proxy sidecar)";
    private static final String CLIENT_IMAGE_PREFIX = "autostopper-release-candidate-client";
    private static final List<String> CLIENT_IMAGE_FILES =
            List.of("Dockerfile", "package.json", "package-lock.json", "client.js");
    /** Set to 1 to run the scenarios one after another on a small Docker host. */
    private static final String PARALLELISM_VARIABLE = "E2E_PARALLEL_SCENARIOS";
    /**
     * Two lanes finish as early as three. AutoStopper looks for idle servers once a minute, so failed-stop
     * needs two of those checks, which is about as long as the other two scenarios take together. A third
     * lane would only slow its cold start, and missing a check costs a whole minute.
     */
    private static final int DEFAULT_PARALLELISM = 2;

    private final Path pluginArtifact;
    private final Path outputDirectory;
    private final Path workDirectory;
    private final Path evidenceDirectory;
    private final Path repositoryDirectory;
    private final Path composeFile;
    private final String projectVersion;
    private final Deadline deadline = new Deadline(GLOBAL_TIMEOUT);
    private String candidateHash;
    private String clientImage;

    private ReleaseCandidateE2EHarness(
            Path pluginArtifact, Path outputDirectory, String projectVersion, Path repositoryDirectory) {
        this.pluginArtifact = pluginArtifact.toAbsolutePath().normalize();
        this.outputDirectory = outputDirectory.toAbsolutePath().normalize();
        this.workDirectory = this.outputDirectory.resolve("work");
        this.evidenceDirectory = this.outputDirectory.resolve("evidence");
        this.repositoryDirectory = repositoryDirectory.toAbsolutePath().normalize();
        this.composeFile = this.repositoryDirectory.resolve("e2e/docker-compose.yml");
        this.projectVersion = projectVersion;
    }

    public static void main(String[] arguments) throws Exception {
        if (arguments.length != 4) {
            throw new IllegalArgumentException("Expected arguments: <packaged-plugin-jar> <output-directory> "
                    + "<project-version> <repository-directory>");
        }
        ReleaseCandidateE2EHarness harness = new ReleaseCandidateE2EHarness(
                Path.of(arguments[0]), Path.of(arguments[1]), arguments[2], Path.of(arguments[3]));
        harness.run();
    }

    private void run() throws Exception {
        requirePackagedArtifact();
        requireFixture();
        Files.createDirectories(outputDirectory);
        deleteRecursively(workDirectory);
        deleteRecursively(evidenceDirectory);
        Files.createDirectories(workDirectory);
        Files.createDirectories(evidenceDirectory);
        candidateHash = sha256(pluginArtifact);
        writeCandidateManifest();

        requireSuccess(command(COMMAND_TIMEOUT, "docker", "version", "--format", "{{.Server.Version}}"),
                "Docker daemon is unavailable");
        requireSuccess(command(COMMAND_TIMEOUT, "docker", "compose", "version"),
                "Docker Compose v2 is unavailable");
        int parallelism = scenarioParallelism();
        Instant imagesStartedAt = Instant.now();
        prepareImages();
        captureImageEvidence();
        System.out.println("Prepared the release-candidate E2E images in " + seconds(imagesStartedAt));

        try {
            requireAllPassed(runScenarios(parallelism));
        } finally {
            cleanupWorkDirectoryBestEffort();
        }
        System.out.println("All release-candidate Docker/Minecraft E2E scenarios passed for candidate SHA-256 "
                + candidateHash + ". Evidence: " + evidenceDirectory);
    }

    private void requirePackagedArtifact() throws IOException {
        if (!Files.isRegularFile(pluginArtifact)) {
            throw new IllegalStateException("Packaged candidate JAR does not exist: " + pluginArtifact);
        }
        if (!pluginArtifact.getFileName().toString().endsWith(".jar")
                || pluginArtifact.getFileName().toString().startsWith("original-")) {
            throw new IllegalStateException("Release-candidate E2E requires the final shaded JAR: " + pluginArtifact);
        }
    }

    private void requireFixture() throws IOException {
        List<Path> required = new ArrayList<>(List.of(
                composeFile,
                repositoryDirectory.resolve("e2e/docker-api-fault-proxy.js"),
                repositoryDirectory.resolve("e2e/backend/Dockerfile")));
        CLIENT_IMAGE_FILES.forEach(file -> required.add(repositoryDirectory.resolve("e2e/client").resolve(file)));
        for (Path path : required) {
            if (!Files.isRegularFile(path)) {
                throw new IllegalStateException("Release-candidate fixture file is missing: " + path);
            }
        }
        String compose = Files.readString(composeFile, StandardCharsets.UTF_8);
        for (String pin : List.of("image: " + BACKEND_IMAGE, "VERSION: \"" + MINECRAFT_VERSION + "\"",
                "PURPUR_BUILD: \"" + PURPUR_BUILD + "\"")) {
            if (!compose.contains(pin)) {
                throw new IllegalStateException("E2E Compose fixture does not pin " + pin);
            }
        }
        // The E2E must exercise the same socket proxy that operators deploy from the examples and
        // the quick starts.
        for (String file : List.of("examples/velocity-legacy/docker-compose.yml",
                "examples/velocity-stable/docker-compose.yml", "examples/velocity-preview/docker-compose.yml",
                "README.md", "docs/modrinth.md", "docs/security.md", "docs/migration-2.2.0-to-2.3.0.md")) {
            Path pinned = repositoryDirectory.resolve(file);
            if (!Files.readString(pinned, StandardCharsets.UTF_8).contains("image: " + SOCKET_PROXY_IMAGE)) {
                throw new IllegalStateException("E2E socket proxy " + SOCKET_PROXY_IMAGE
                        + " differs from the image pinned in " + pinned);
            }
        }
    }

    /** The pulls and the client build do not depend on each other, so they share the wait for the network. */
    private void prepareImages() throws Exception {
        Map<String, ThrowingSupplier<Void>> tasks = new LinkedHashMap<>();
        tasks.put("current proxy image", () -> pullImage(velocityImage()));
        tasks.put("Minecraft backend image and server files", () -> {
            pullImage(BACKEND_IMAGE);
            return buildServerFilesImage();
        });
        tasks.put("Docker socket proxy image", () -> pullImage(SOCKET_PROXY_IMAGE));
        tasks.put("headless Minecraft client image", this::buildClientImage);

        IllegalStateException failure = null;
        try (ExecutorService executor = Executors.newFixedThreadPool(tasks.size())) {
            Map<String, Future<Void>> running = new LinkedHashMap<>();
            tasks.forEach((name, task) -> running.put(name, executor.submit(task::get)));
            for (Map.Entry<String, Future<Void>> task : running.entrySet()) {
                try {
                    task.getValue().get();
                } catch (ExecutionException error) {
                    failure = collect(failure, "Could not prepare the " + task.getKey(), error.getCause());
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }

    private Void pullImage(String image) throws Exception {
        requireSuccess(command(IMAGE_TIMEOUT, "docker", "pull", image), "Could not pull " + image);
        return null;
    }

    private static IllegalStateException collect(IllegalStateException first, String message, Throwable cause) {
        IllegalStateException failure = new IllegalStateException(message + ": " + cause.getMessage(), cause);
        if (first == null) {
            return failure;
        }
        first.addSuppressed(failure);
        return first;
    }

    /**
     * Compatibility-canary overrides (issue #62). Each defaults to the
     * pinned release-candidate runtime so deterministic gates are
     * unaffected unless the canary workflow exports them.
     */
    private static String canaryEnv(String key, String fallback) {
        String value = System.getenv(key);
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private static String velocityImage() {
        return canaryEnv("E2E_VELOCITY_IMAGE", VELOCITY_IMAGE);
    }

    private static String velocityVersion() {
        return canaryEnv("E2E_VELOCITY_VERSION", PINNED_VELOCITY_VERSION);
    }

    private static String velocityBuild() {
        return canaryEnv("E2E_VELOCITY_BUILD_ID", PINNED_VELOCITY_BUILD);
    }

    private Void buildClientImage() throws Exception {
        Path clientDirectory = repositoryDirectory.resolve("e2e/client");
        // Hash everything the image contains: a tag shared by two different clients would let a run in
        // another checkout replace the client under this one.
        StringBuilder contents = new StringBuilder();
        for (String file : CLIENT_IMAGE_FILES) {
            contents.append(file).append('=').append(sha256(clientDirectory.resolve(file))).append('\n');
        }
        Path manifest = evidenceDirectory.resolve("client-image-files.txt");
        Files.writeString(manifest, contents, StandardCharsets.UTF_8);
        clientImage = CLIENT_IMAGE_PREFIX + ":" + sha256(manifest).substring(0, 16);
        requireSuccess(command(IMAGE_TIMEOUT, repositoryDirectory, Map.of(),
                        "docker", "build", "--tag", clientImage, clientDirectory.toString()),
                "Could not build the pinned headless Minecraft client image");
        return null;
    }

    private Void buildServerFilesImage() throws Exception {
        requireSuccess(command(IMAGE_TIMEOUT, "docker", "build", "--tag", SERVER_FILES_IMAGE,
                        "--build-arg", "BACKEND_IMAGE=" + BACKEND_IMAGE,
                        "--build-arg", "MINECRAFT_VERSION=" + MINECRAFT_VERSION,
                        "--build-arg", "PURPUR_BUILD=" + PURPUR_BUILD,
                        repositoryDirectory.resolve("e2e/backend").toString()),
                "Could not fetch and patch the pinned Purpur server files");
        return null;
    }

    /**
     * Gives the backend the server files that it would otherwise download and patch during the first join.
     * That work took about half of the minute between two idle checks and says nothing about AutoStopper.
     */
    private void copyServerFiles(ScenarioContext context) throws Exception {
        String owner = context.environment.get("E2E_HOST_UID") + ":" + context.environment.get("E2E_HOST_GID");
        // Named, so that cleanup also removes a copy that outlived its timeout and still holds the volume.
        requireSuccess(command(SERVER_FILES_TIMEOUT, "docker", "run", "--rm", "--name", context.serverFilesContainer(),
                        "--network", "none", "--user", "0",
                        "--volume", context.backendVolume() + ":/data",
                        "--volume", composePath(context.work.resolve("backend-config")) + ":/config:ro",
                        "--entrypoint", "/bin/sh", SERVER_FILES_IMAGE,
                        "-c", "cp -r /server-files/. /config/. /data/ && chown -R " + owner + " /data"),
                "Could not copy the Purpur server files for " + context.scenario.id);
    }

    private static int scenarioParallelism() {
        String value = System.getenv(PARALLELISM_VARIABLE);
        if (value == null || value.isBlank()) {
            return DEFAULT_PARALLELISM;
        }
        if (!value.trim().matches("[1-9]")) {
            throw new IllegalArgumentException(PARALLELISM_VARIABLE + " must be a number from 1 to 9: " + value);
        }
        return Integer.parseInt(value.trim());
    }

    /**
     * Runs every scenario, each in its own Compose project, and always waits for all of them: one failure
     * neither hides nor interrupts the others.
     */
    private List<ScenarioResult> runScenarios(int parallelism) throws Exception {
        List<ScenarioResult> results = new ArrayList<>();
        try (ExecutorService executor = Executors.newFixedThreadPool(parallelism)) {
            List<Future<ScenarioResult>> running = new ArrayList<>();
            for (Scenario scenario : Scenario.values()) {
                running.add(executor.submit(() -> runScenario(scenario)));
            }
            for (Future<ScenarioResult> result : running) {
                results.add(result.get());
            }
        } finally {
            writeSummary(results);
        }
        return results;
    }

    private void requireAllPassed(List<ScenarioResult> results) {
        IllegalStateException failure = null;
        for (ScenarioResult result : results) {
            if (result.failure != null) {
                failure = collect(failure, "Release-candidate scenario " + result.scenario + " failed", result.failure);
            }
        }
        if (failure != null) {
            throw failure;
        }
        if (results.size() != Scenario.values().length) {
            throw new IllegalStateException("Expected " + Scenario.values().length + " scenario results, got "
                    + results.size());
        }
    }

    /** Never throws for a failed scenario; the result carries the failure. */
    private ScenarioResult runScenario(Scenario scenario) {
        Instant startedAt = Instant.now();
        PhaseTimer phases = new PhaseTimer();
        ScenarioContext context;
        try {
            context = createScenario(scenario, phases);
        } catch (Exception error) {
            return new ScenarioResult(scenario.id, Duration.between(startedAt, Instant.now()), error);
        }
        System.out.println("Running release-candidate scenario " + scenario.id + " in " + context.project + "...");
        Throwable failure = null;
        try {
            startStack(context);
            switch (scenario) {
                case HAPPY_PATH -> runHappyPath(context);
                case NEVER_READY -> runNeverReady(context);
                case FAILED_STOP -> runFailedStop(context);
            }
            assertOnlyAllowedEngineApiCalls(context);
            assertProxyStackRunning(context);
        } catch (Throwable error) {
            failure = error;
        }
        phases.start("evidence and teardown");
        captureScenarioEvidence(context, failure);
        List<String> cleanupErrors = cleanupScenario(context);
        if (!cleanupErrors.isEmpty()) {
            IllegalStateException cleanupFailure = new IllegalStateException("Cleanup remained incomplete for "
                    + scenario.id + ": " + String.join("; ", cleanupErrors));
            if (failure == null) {
                failure = cleanupFailure;
            } else {
                failure.addSuppressed(cleanupFailure);
            }
        }
        ScenarioResult result = new ScenarioResult(
                scenario.id, Duration.between(startedAt, Instant.now()), failure);
        String line = (result.passed() ? "PASS " : "FAIL ") + scenario.id + " after " + result.duration
                + " (" + phases.finish() + ")";
        writeBestEffort(context.evidence.resolve("result.txt"), line);
        System.out.println(line);
        return result;
    }

    private void startStack(ScenarioContext context) throws Exception {
        String scenario = context.scenario.id;
        CommandResult rendered = compose(context, COMMAND_TIMEOUT, "config");
        requireSuccess(rendered, "Compose fixture is invalid for " + scenario);
        Files.writeString(context.evidence.resolve("compose-config.yml"), rendered.output(), StandardCharsets.UTF_8);

        // Creating the backend also creates its data volume, which Compose then removes with the project.
        requireSuccess(compose(context, IMAGE_TIMEOUT, "create", "backend"),
                "Could not create the stopped Minecraft backend for " + scenario);
        copyServerFiles(context);
        assertContainerRunning(context.backendContainer, false,
                "Backend must be stopped before the first client request");
        // Velocity's depends_on starts the socket proxy and the relay, but not the backend.
        requireSuccess(compose(context, IMAGE_TIMEOUT, "up", "--detach", "velocity"),
                "Could not start the Velocity proxy for " + scenario);
        assertContainerRunning(context.backendContainer, false, "Starting the proxy must not start the backend");
        waitForProxyStartup(context);
        assertCandidateIdentity(context);
        assertDockerAccess(context);
    }

    private void runHappyPath(ScenarioContext context) throws Exception {
        context.phases.start("cold join");
        List<String> names = List.of("E2EAlpha", "E2EBeta", "E2EGamma");
        String output = runClients(context, "simultaneous", names, "spawn", null, Duration.ofMinutes(3));
        for (String name : names) {
            requireContains(output, "\"event\":\"spawn\",\"name\":\"" + name + "\"",
                    "Headless client did not reach the backend: " + name);
        }
        waitForBackendPlayers(context, names);
        assertBackendVersion(context);
        assertAuditCount(context, DockerCall.START, 1,
                "Simultaneous clients must execute exactly one Docker start");
        assertSocketProxyRefusesOtherCalls(context);

        context.phases.start("idle stop");
        waitForContainerRunning(context.backendContainer, false, IDLE_STOP_TIMEOUT,
                "Backend did not stop after all clients became idle");
        waitForProxyLog(context, "Stopped server: backend", COMMAND_TIMEOUT);
        // The relay saw the stop, so AutoStopper stopped the backend; it did not crash or exit by itself.
        waitForAuditCount(context, DockerCall.STOP, 1, COMMAND_TIMEOUT);
        assertAuditCount(context, DockerCall.STOP, 1, "Idle stop must execute exactly one Docker stop");

        context.phases.start("restart join");
        String restartName = "E2ERestart";
        String restart = runClients(context, "restart", List.of(restartName), "spawn", null,
                Duration.ofMinutes(3));
        requireContains(restart, "\"event\":\"spawn\",\"name\":\"" + restartName + "\"",
                "Client did not reach the backend after idle restart");
        waitForBackendPlayers(context, List.of(restartName));
        assertAuditCount(context, DockerCall.START, 2,
                "Idle restart must execute one additional Docker start");
    }

    private void runNeverReady(ScenarioContext context) throws Exception {
        context.phases.start("refused join");
        String output = runClients(context, "never-ready", List.of("E2ENotReady"), "message",
                "remained unreachable", Duration.ofSeconds(50));
        requireContains(output, "remained unreachable",
                "Never-ready client did not receive the typed readiness error");
        if (output.contains("\"event\":\"spawn\"")) {
            throw new IllegalStateException("Never-ready client must not reach the backend"
                    + System.lineSeparator() + output);
        }
        assertContainerRunning(context.backendContainer, true,
                "Never-ready injection must leave the started backend running");
        assertAuditCount(context, DockerCall.START, 1,
                "Never-ready scenario must start the backend once");
        String logs = proxyLogs(context);
        requireContains(logs, "failed minecraft_status readiness",
                "Proxy did not report the typed readiness failure");
        requireContains(logs, "remained unreachable",
                "Proxy readiness failure did not retain the expected diagnostic");
    }

    private void runFailedStop(ScenarioContext context) throws Exception {
        context.phases.start("cold join");
        String output = runClients(context, "failed-stop", List.of("E2EStopFail"), "spawn", null,
                Duration.ofMinutes(3));
        requireContains(output, "\"event\":\"spawn\",\"name\":\"E2EStopFail\"",
                "Failed-stop scenario client did not reach the backend");
        waitForBackendPlayers(context, List.of("E2EStopFail"));
        assertBackendVersion(context);

        context.phases.start("failed stop");
        waitForAuditCount(context, DockerCall.STOP, 1, IDLE_STOP_TIMEOUT);
        assertContainerRunning(context.backendContainer, true,
                "Injected first stop failure must leave the backend running");
        waitForProxyLog(context, "failed for server backend with FAILED; retrying", COMMAND_TIMEOUT);

        context.phases.start("stop retry");
        waitForAuditCount(context, DockerCall.STOP, 2, RETRY_STOP_TIMEOUT);
        waitForContainerRunning(context.backendContainer, false, COMMAND_TIMEOUT,
                "Backend did not stop after the bounded retry");
        waitForProxyLog(context, "Stopped server: backend", COMMAND_TIMEOUT);
        List<String> stops = auditEntries(context, DockerCall.STOP);
        if (stops.size() != 2 || !stops.get(0).endsWith(" 500 injected") || !stops.get(1).endsWith(" 204")) {
            throw new IllegalStateException("Expected one injected stop failure followed by a successful stop, got "
                    + stops + System.lineSeparator() + dockerAudit(context));
        }
    }

    private void assertDockerAccess(ScenarioContext context) throws Exception {
        waitForProxyLog(context, SIDECAR_ENDPOINT_LOG, COMMAND_TIMEOUT);
        waitForProxyLog(context, "preflight healthy: 1 mapping(s) checked", COMMAND_TIMEOUT);
    }

    /** Every request that reached Docker was an inspect, start, or stop of the mapped backend. */
    private void assertOnlyAllowedEngineApiCalls(ScenarioContext context) throws Exception {
        String container = context.backendContainer;
        Set<String> allowed = Set.of("GET /_ping", "GET /containers/" + container + "/json",
                "POST /containers/" + container + "/start", "POST /containers/" + container + "/stop");
        List<String> unexpected = dockerAudit(context).lines()
                .filter(line -> line.startsWith("AUDIT "))
                .filter(line -> {
                    String[] parts = line.split(" ");
                    return parts.length < 4 || !allowed.contains(parts[1] + " " + parts[2]);
                })
                .toList();
        if (!unexpected.isEmpty()) {
            throw new IllegalStateException("Unexpected Engine API calls reached Docker: " + unexpected);
        }
    }

    /** The example allowlist refuses everything beyond inspect, start, and stop. */
    private void assertSocketProxyRefusesOtherCalls(ScenarioContext context) throws Exception {
        Map<String, String> forbidden = new LinkedHashMap<>();
        forbidden.put("POST", "/containers/create");
        forbidden.put("GET", "/containers/json");
        for (Map.Entry<String, String> call : forbidden.entrySet()) {
            CommandResult result = command(COMMAND_TIMEOUT, "docker", "exec", context.velocityContainer,
                    "curl", "--silent", "--output", "/dev/null", "--write-out", "%{http_code}",
                    "--max-time", "10", "--request", call.getKey(),
                    "http://autostopper-docker:2375" + call.getValue());
            requireSuccess(result, "Could not call the socket proxy from Velocity");
            if (!result.output().trim().equals("403")) {
                throw new IllegalStateException("Socket proxy must refuse " + call.getKey() + " " + call.getValue()
                        + " with 403, got " + result.output().trim());
            }
        }
    }

    private String runClients(ScenarioContext context, String label, List<String> names,
            String expectation, String expectedMessage, Duration clientDeadline) throws Exception {
        List<String> arguments = new ArrayList<>(List.of(
                "--profile", "clients", "run", "--rm", "--no-deps",
                "--env", "E2E_NAMES=" + String.join(",", names),
                "--env", "E2E_EXPECT=" + expectation,
                "--env", "E2E_TIMEOUT_MILLIS=" + clientDeadline.toMillis()));
        if (expectedMessage != null) {
            arguments.add("--env");
            arguments.add("E2E_MESSAGE=" + expectedMessage);
        }
        arguments.add("client");
        CommandResult result = compose(context, CLIENT_TIMEOUT, arguments.toArray(String[]::new));
        Files.writeString(context.evidence.resolve("client-" + label + ".log"), result.output(),
                StandardCharsets.UTF_8);
        requireSuccess(result, "Headless Minecraft client batch failed for " + context.scenario.id + "/" + label);
        requireContains(result.output(), "\"event\":\"batch-passed\"",
                "Headless client batch did not report success");
        return result.output();
    }

    private void waitForBackendPlayers(ScenarioContext context, List<String> names) throws Exception {
        waitUntil(COMMAND_TIMEOUT, "backend join markers for " + names, () -> {
            String logs = containerLogs(context.backendContainer);
            return names.stream().allMatch(name -> logs.contains(name + " joined the game"));
        });
    }

    private void assertBackendVersion(ScenarioContext context) throws Exception {
        requireContains(containerLogs(context.backendContainer),
                "Loading Purpur " + MINECRAFT_VERSION + "-" + PURPUR_BUILD + "-",
                "Backend must run the pinned Purpur build");
    }

    private void waitForProxyStartup(ScenarioContext context) throws Exception {
        waitForProxy(context, PROXY_STARTUP_TIMEOUT, "Velocity and AutoStopper startup", () -> {
            String logs = proxyLogs(context);
            return logs.contains("Loaded plugin autostopper " + projectVersion + " by criseda")
                    && logs.contains("AutoStopper plugin initialized!")
                    && logs.contains("Done (");
        });
    }

    private void assertCandidateIdentity(ScenarioContext context) throws Exception {
        CommandResult hash = command(COMMAND_TIMEOUT, "docker", "exec", context.velocityContainer,
                "sha256sum", "/server/plugins/AutoStopper.jar");
        requireSuccess(hash, "Could not hash the candidate JAR inside the proxy");
        if (!hash.output().startsWith(candidateHash + " ")) {
            throw new IllegalStateException("Proxy candidate hash differs from packaged artifact: " + hash.output());
        }
        Files.writeString(context.evidence.resolve("candidate-sha256.txt"), hash.output(), StandardCharsets.UTF_8);
    }

    private void waitForProxyLog(ScenarioContext context, String marker, Duration timeout) throws Exception {
        waitForProxy(context, timeout, "proxy log marker: " + marker, () -> proxyLogs(context).contains(marker));
    }

    private void waitForAuditCount(ScenarioContext context, DockerCall call, int expected, Duration timeout)
            throws Exception {
        waitForProxy(context, timeout, "Docker audit count " + expected + " for " + call,
                () -> auditEntries(context, call).size() >= expected);
    }

    /** Waits for something only a live proxy stack can produce, and fails at once when a part of it exited. */
    private void waitForProxy(ScenarioContext context, Duration timeout, String description,
            ThrowingSupplier<Boolean> condition) throws Exception {
        waitUntil(timeout, description, () -> {
            // Read the state first: output written just before an exit still satisfies the condition.
            List<String> stopped = stoppedProxyContainers(context);
            if (condition.get()) {
                return true;
            }
            if (!stopped.isEmpty()) {
                throw new StackExitedException(stopped + " exited while waiting for " + description
                        + System.lineSeparator() + containerLogs(stopped.getFirst()));
            }
            return false;
        });
    }

    private void assertProxyStackRunning(ScenarioContext context) throws Exception {
        List<String> stopped = stoppedProxyContainers(context);
        if (!stopped.isEmpty()) {
            throw new IllegalStateException("Proxy stack must survive the whole scenario, but exited: " + stopped);
        }
    }

    private List<String> stoppedProxyContainers(ScenarioContext context) throws Exception {
        List<String> containers =
                List.of(context.velocityContainer, context.socketProxyContainer, context.faultProxyContainer);
        List<String> arguments = new ArrayList<>(List.of("docker", "inspect", "--format", "{{.State.Running}}"));
        arguments.addAll(containers);
        CommandResult state = command(COMMAND_TIMEOUT, arguments.toArray(String[]::new));
        requireSuccess(state, "Could not inspect the proxy stack");
        List<String> running = state.output().lines().map(String::trim).toList();
        if (running.size() != containers.size()) {
            throw new IllegalStateException("Unexpected proxy stack state: " + state.output());
        }
        List<String> stopped = new ArrayList<>();
        for (int index = 0; index < containers.size(); index++) {
            if (!running.get(index).equals("true")) {
                stopped.add(containers.get(index));
            }
        }
        return stopped;
    }

    private void assertAuditCount(ScenarioContext context, DockerCall call, int expected, String message)
            throws Exception {
        int actual = auditEntries(context, call).size();
        if (actual != expected) {
            throw new IllegalStateException(message + ": expected " + expected + ", got " + actual
                    + System.lineSeparator() + dockerAudit(context));
        }
    }

    /** Engine API relay audit entries for one call on the backend: {@code AUDIT POST /containers/<name>/start 204}. */
    private List<String> auditEntries(ScenarioContext context, DockerCall call) throws Exception {
        String prefix = "AUDIT POST /containers/" + context.backendContainer + "/"
                + call.name().toLowerCase(Locale.ROOT) + " ";
        return dockerAudit(context).lines().filter(line -> line.startsWith(prefix)).toList();
    }

    private String dockerAudit(ScenarioContext context) throws Exception {
        return containerLogs(context.faultProxyContainer);
    }

    private String proxyLogs(ScenarioContext context) throws Exception {
        return containerLogs(context.velocityContainer);
    }

    private String containerLogs(String container) throws Exception {
        CommandResult logs = command(COMMAND_TIMEOUT, "docker", "logs", container);
        requireSuccess(logs, "Could not read logs for " + container);
        return logs.output();
    }

    private void waitForContainerRunning(String container, boolean running, Duration timeout, String message)
            throws Exception {
        try {
            waitUntil(timeout, message, () -> containerRunning(container) == running);
        } catch (IllegalStateException error) {
            throw new IllegalStateException(message, error);
        }
    }

    private void assertContainerRunning(String container, boolean expected, String message) throws Exception {
        boolean actual = containerRunning(container);
        if (actual != expected) {
            throw new IllegalStateException(message + ": expected running=" + expected + ", got " + actual);
        }
    }

    private boolean containerRunning(String container) throws Exception {
        CommandResult state = command(COMMAND_TIMEOUT, "docker", "inspect", "--format",
                "{{.State.Running}}", container);
        requireSuccess(state, "Could not inspect container state for " + container);
        return Boolean.parseBoolean(state.output().trim());
    }

    private void waitUntil(Duration timeout, String description, ThrowingSupplier<Boolean> condition)
            throws Exception {
        Duration bounded = deadline.bound(timeout);
        long finishAt = System.nanoTime() + bounded.toNanos();
        Exception lastError = null;
        while (System.nanoTime() < finishAt) {
            try {
                if (condition.get()) {
                    return;
                }
                lastError = null;
            } catch (StackExitedException | InterruptedException error) {
                throw error;
            } catch (Exception error) {
                // One failed poll is not a verdict; the next one decides, and a timeout reports the last error.
                lastError = error;
            }
            Thread.sleep(Math.min(POLL_INTERVAL.toMillis(),
                    Math.max(1, Duration.ofNanos(finishAt - System.nanoTime()).toMillis())));
        }
        throw new IllegalStateException("Timed out after " + bounded + " waiting for " + description, lastError);
    }

    private ScenarioContext createScenario(Scenario scenario, PhaseTimer phases) throws Exception {
        String nonce = Long.toUnsignedString(System.nanoTime(), 36).toLowerCase(Locale.ROOT);
        String project = "autostopper-e2e-" + scenario.id + "-" + ProcessHandle.current().pid() + "-" + nonce;
        Path scenarioDirectory = workDirectory.resolve(scenario.id);
        Path velocityData = scenarioDirectory.resolve("velocity");
        Path backendConfig = scenarioDirectory.resolve("backend-config");
        Path scenarioEvidence = evidenceDirectory.resolve(scenario.id);
        deleteRecursively(scenarioDirectory);
        Files.createDirectories(velocityData.resolve("plugins/autostopper"));
        Files.createDirectories(backendConfig);
        Files.createDirectories(scenarioEvidence);
        makeWorldWritable(velocityData);

        Files.copy(pluginArtifact, velocityData.resolve("plugins/AutoStopper.jar"),
                StandardCopyOption.REPLACE_EXISTING);
        Files.writeString(velocityData.resolve("velocity.toml"), velocityConfig(), StandardCharsets.UTF_8);
        Files.writeString(velocityData.resolve("plugins/autostopper/config.yml"),
                pluginConfig(scenario, project + "-backend"), StandardCharsets.UTF_8);
        Files.writeString(backendConfig.resolve("bukkit.yml"), """
                settings:
                  connection-throttle: -1
                """, StandardCharsets.UTF_8);
        Path faultProxy = normalizedScript("e2e/docker-api-fault-proxy.js",
                scenarioDirectory.resolve("docker-api-fault-proxy.js"));

        Map<String, String> environment = new LinkedHashMap<>();
        environment.put("E2E_BACKEND_CONTAINER", project + "-backend");
        environment.put("E2E_VELOCITY_CONTAINER", project + "-velocity");
        environment.put("E2E_SOCKET_PROXY_CONTAINER", project + "-socket-proxy");
        environment.put("E2E_FAULT_PROXY_CONTAINER", project + "-fault-proxy");
        environment.put("E2E_SOCKET_PROXY_IMAGE", SOCKET_PROXY_IMAGE);
        environment.put("E2E_FAULT_PROXY", composePath(faultProxy));
        environment.put("E2E_FAIL_STOP_CONTAINER", scenario == Scenario.FAILED_STOP ? project + "-backend" : "");
        environment.put("E2E_VELOCITY_DATA", composePath(velocityData));
        environment.put("E2E_CLIENT_IMAGE", clientImage);
        environment.put("E2E_VELOCITY_IMAGE", velocityImage());
        environment.put("E2E_VELOCITY_VERSION", velocityVersion());
        environment.put("E2E_VELOCITY_BUILD_ID", velocityBuild());
        environment.put("E2E_HOST_UID", hostIdentity("-u"));
        environment.put("E2E_HOST_GID", hostIdentity("-g"));
        return new ScenarioContext(scenario, project, project + "-velocity", project + "-backend",
                project + "-socket-proxy", project + "-fault-proxy", scenarioDirectory, scenarioEvidence,
                environment, phases);
    }

    private String pluginConfig(Scenario scenario, String backendContainer) {
        int readinessPort = scenario == Scenario.NEVER_READY ? 25_566 : 25_565;
        int readinessTimeout = scenario == Scenario.NEVER_READY ? 10 : 180;
        return """
                inactivity_timeout_seconds: 1
                shutdown_timeout_seconds: 10
                stop_retry:
                  max_attempts: 2
                  initial_backoff_seconds: 1
                  max_backoff_seconds: 1
                monitored_servers:
                  - server_name: backend
                    container_name: %s
                    readiness:
                      strategy: minecraft_status
                      target_host: backend
                      target_port: %d
                      probe_interval_millis: 500
                      timeout_seconds: %d
                      connect_timeout_millis: 500
                      read_timeout_millis: 1000
                """.formatted(backendContainer, readinessPort, readinessTimeout);
    }

    private String velocityConfig() {
        return """
                config-version = "2.8"
                bind = "0.0.0.0:25577"
                motd = "AutoStopper release-candidate E2E"
                show-max-players = 10
                online-mode = false
                force-key-authentication = false
                player-info-forwarding-mode = "none"
                ping-passthrough = "disabled"

                [advanced]
                login-ratelimit = 0
                read-timeout = 240000

                [servers]
                backend = "backend:25565"
                try = ["backend"]

                [forced-hosts]
                """;
    }

    private Path normalizedScript(String repositoryPath, Path destination) throws IOException {
        String content = Files.readString(repositoryDirectory.resolve(repositoryPath), StandardCharsets.UTF_8)
                .replace("\r\n", "\n");
        Files.writeString(destination, content, StandardCharsets.UTF_8);
        makeExecutable(destination);
        return destination.toAbsolutePath().normalize();
    }

    private void makeWorldWritable(Path directory) {
        try {
            Files.setPosixFilePermissions(directory, EnumSet.allOf(PosixFilePermission.class));
        } catch (IOException | UnsupportedOperationException ignored) {
            // Docker Desktop bind mounts do not expose POSIX permissions to the Windows host.
        }
    }

    private void makeExecutable(Path path) {
        try {
            Set<PosixFilePermission> permissions = Files.getPosixFilePermissions(path);
            permissions.add(PosixFilePermission.OWNER_EXECUTE);
            permissions.add(PosixFilePermission.GROUP_EXECUTE);
            permissions.add(PosixFilePermission.OTHERS_EXECUTE);
            Files.setPosixFilePermissions(path, permissions);
        } catch (IOException | UnsupportedOperationException ignored) {
            // The entrypoint invokes the normalized scripts explicitly on Docker Desktop.
        }
    }

    private String hostIdentity(String option) {
        if (System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("windows")) {
            return "1000";
        }
        try {
            CommandResult result = runCommand(Duration.ofSeconds(5), "id", option);
            return result.exitCode() == 0 ? result.output().trim() : "1000";
        } catch (Exception ignored) {
            return "1000";
        }
    }

    private String composePath(Path path) {
        return path.toAbsolutePath().normalize().toString().replace('\\', '/');
    }

    private CommandResult compose(ScenarioContext context, Duration timeout, String... arguments) throws Exception {
        return command(timeout, repositoryDirectory, context.environment, composeCommand(context, arguments));
    }

    private CommandResult rawCompose(ScenarioContext context, Duration timeout, String... arguments) throws Exception {
        return runCommand(timeout, repositoryDirectory, context.environment, composeCommand(context, arguments));
    }

    private List<String> composeCommand(ScenarioContext context, String... arguments) {
        List<String> command = new ArrayList<>(List.of(
                "docker", "compose", "--ansi", "never", "--project-name", context.project,
                "--file", composeFile.toString()));
        command.addAll(List.of(arguments));
        return command;
    }

    private CommandResult command(Duration timeout, String... arguments) throws Exception {
        return command(timeout, repositoryDirectory, Map.of(), arguments);
    }

    private CommandResult rawCommand(Duration timeout, String... arguments) throws Exception {
        return runCommand(timeout, repositoryDirectory, Map.of(), List.of(arguments));
    }

    private CommandResult command(Duration timeout, Path directory, Map<String, String> environment,
            String... arguments) throws Exception {
        return command(timeout, directory, environment, List.of(arguments));
    }

    private CommandResult command(Duration timeout, Path directory, Map<String, String> environment,
            List<String> arguments) throws Exception {
        return runCommand(deadline.bound(timeout), directory, environment, arguments);
    }

    private void captureScenarioEvidence(ScenarioContext context, Throwable failure) {
        if (failure != null) {
            writeBestEffort(context.evidence.resolve("failure.txt"), failure.toString());
        }
        captureBestEffort(context.evidence.resolve("compose-ps.json"),
                () -> rawCompose(context, COMMAND_TIMEOUT, "ps", "--all", "--format", "json"));
        captureBestEffort(context.evidence.resolve("compose.log"),
                () -> rawCompose(context, COMMAND_TIMEOUT, "logs", "--no-color", "--timestamps"));
        captureBestEffort(context.evidence.resolve("velocity-inspect.json"),
                () -> rawCommand(COMMAND_TIMEOUT, "docker", "inspect", context.velocityContainer));
        captureBestEffort(context.evidence.resolve("backend-inspect.json"),
                () -> rawCommand(COMMAND_TIMEOUT, "docker", "inspect", context.backendContainer));
        captureBestEffort(context.evidence.resolve("docker-api-audit.log"),
                () -> rawCommand(COMMAND_TIMEOUT, "docker", "logs", context.faultProxyContainer));
        captureBestEffort(context.evidence.resolve("socket-proxy.log"),
                () -> rawCommand(COMMAND_TIMEOUT, "docker", "logs", context.socketProxyContainer));
        captureBestEffort(context.evidence.resolve("project-containers.txt"),
                () -> rawCommand(COMMAND_TIMEOUT, "docker", "ps", "--all", "--no-trunc", "--filter",
                        "label=com.docker.compose.project=" + context.project));
        captureBestEffort(context.evidence.resolve("project-networks.txt"),
                () -> rawCommand(COMMAND_TIMEOUT, "docker", "network", "ls", "--no-trunc", "--filter",
                        "label=com.docker.compose.project=" + context.project));
        captureBestEffort(context.evidence.resolve("project-volumes.txt"),
                () -> rawCommand(COMMAND_TIMEOUT, "docker", "volume", "ls", "--filter",
                        "label=com.docker.compose.project=" + context.project));
    }

    private void captureBestEffort(Path destination, ThrowingSupplier<CommandResult> action) {
        try {
            CommandResult result = action.get();
            Files.writeString(destination, "exit=" + result.exitCode() + System.lineSeparator() + result.output(),
                    StandardCharsets.UTF_8);
        } catch (Exception error) {
            writeBestEffort(destination, "capture failed: " + error);
        }
    }

    private List<String> cleanupScenario(ScenarioContext context) {
        List<String> errors = new ArrayList<>();
        try {
            // Every check is done and the evidence is saved, so the containers get no time to stop by themselves.
            CommandResult result = rawCompose(
                    context, COMMAND_TIMEOUT, "down", "--volumes", "--remove-orphans", "--timeout", "0");
            if (result.exitCode() != 0) {
                writeBestEffort(context.evidence.resolve("cleanup-errors.txt"),
                        "Compose cleanup exited " + result.exitCode() + ": " + result.output());
            }
        } catch (Exception error) {
            writeBestEffort(context.evidence.resolve("cleanup-errors.txt"), "Compose cleanup failed: " + error);
        }
        for (String container : context.containers()) {
            removeContainerBestEffort(container, context.evidence);
        }
        for (String network : context.networks()) {
            try {
                rawCommand(COMMAND_TIMEOUT, "docker", "network", "rm", network);
            } catch (Exception ignored) {
                // Compose down normally removes the project networks; the fallback is best effort.
            }
        }
        for (String volume : context.volumes()) {
            try {
                rawCommand(COMMAND_TIMEOUT, "docker", "volume", "rm", volume);
            } catch (Exception ignored) {
                // Compose down --volumes normally removes the project volumes; the fallback is best effort.
            }
        }
        try {
            deleteRecursively(context.work);
        } catch (IOException error) {
            cleanupBindMountBestEffort(context.work, context.evidence);
        }
        for (String container : context.containers()) {
            verifyResourceAbsent("container", container, errors);
        }
        for (String network : context.networks()) {
            verifyResourceAbsent("network", network, errors);
        }
        for (String volume : context.volumes()) {
            verifyResourceAbsent("volume", volume, errors);
        }
        if (Files.exists(context.work)) {
            errors.add("temporary directory remains: " + context.work);
        }
        for (String error : errors) {
            writeBestEffort(context.evidence.resolve("cleanup-errors.txt"), error);
        }
        return errors;
    }

    private void removeContainerBestEffort(String container, Path evidence) {
        try {
            rawCommand(COMMAND_TIMEOUT, "docker", "rm", "--force", container);
        } catch (Exception error) {
            writeBestEffort(evidence.resolve("cleanup-errors.txt"),
                    "Container cleanup failed for " + container + ": " + error);
        }
    }

    private void verifyResourceAbsent(String type, String name, List<String> errors) {
        try {
            CommandResult result = rawCommand(COMMAND_TIMEOUT, "docker", type, "inspect", name);
            if (result.exitCode() == 0) {
                errors.add(type + " remains: " + name);
            } else {
                String output = result.output().toLowerCase(Locale.ROOT);
                if (!output.contains("no such") && !output.contains("not found")) {
                    errors.add("could not verify absent " + type + " " + name + " (exit "
                            + result.exitCode() + "): " + result.output());
                }
            }
        } catch (Exception error) {
            errors.add("could not verify absent " + type + " " + name + ": " + error);
        }
    }

    private void cleanupBindMountBestEffort(Path target, Path evidence) {
        Path normalized = target.toAbsolutePath().normalize();
        if (!normalized.startsWith(workDirectory) || normalized.equals(workDirectory)) {
            writeBestEffort(evidence.resolve("cleanup-errors.txt"),
                    "Refused cleanup outside a scenario work directory: " + normalized);
            return;
        }
        try {
            rawCommand(COMMAND_TIMEOUT, "docker", "run", "--rm", "--user", "0", "--entrypoint", "/bin/sh",
                    "--volume", composePath(normalized) + ":/cleanup", BACKEND_IMAGE,
                    "-c", "find /cleanup -mindepth 1 -delete");
            deleteRecursively(normalized);
        } catch (Exception error) {
            writeBestEffort(evidence.resolve("cleanup-errors.txt"),
                    "Bind-mount cleanup failed for " + normalized + ": " + error);
        }
    }

    private void cleanupWorkDirectoryBestEffort() {
        try {
            deleteRecursively(workDirectory);
        } catch (IOException ignored) {
            // Individual scenario cleanup records actionable failures with the scenario evidence.
        }
    }

    private void captureImageEvidence() {
        captureBestEffort(evidenceDirectory.resolve("images.json"), () -> command(COMMAND_TIMEOUT,
                "docker", "image", "inspect", velocityImage(), BACKEND_IMAGE, SOCKET_PROXY_IMAGE, SERVER_FILES_IMAGE,
                clientImage));
    }

    private void writeCandidateManifest() throws Exception {
        String commit = System.getenv("GITHUB_SHA");
        if (commit == null || commit.isBlank()) {
            CommandResult result = command(COMMAND_TIMEOUT, "git", "rev-parse", "HEAD");
            commit = result.exitCode() == 0 ? result.output().trim() : "unknown";
        }
        String manifest = """
                {
                  "commit": "%s",
                  "projectVersion": "%s",
                  "artifact": "%s",
                  "size": %d,
                  "sha256": "%s",
                  "velocityImage": "%s",
                  "velocityVersion": "%s",
                  "backendImage": "%s",
                  "socketProxyImage": "%s",
                  "minecraftVersion": "%s",
                  "purpurBuild": "%s"
                }
                """.formatted(json(commit), json(projectVersion), json(pluginArtifact.getFileName().toString()),
                Files.size(pluginArtifact), candidateHash, velocityImage(),
                velocityVersion() + "-" + velocityBuild(), BACKEND_IMAGE, SOCKET_PROXY_IMAGE,
                MINECRAFT_VERSION, PURPUR_BUILD);
        Files.writeString(evidenceDirectory.resolve("candidate-manifest.json"), manifest, StandardCharsets.UTF_8);
    }

    private void writeSummary(List<ScenarioResult> results) {
        StringBuilder summary = new StringBuilder();
        summary.append("candidate_sha256=").append(candidateHash).append(System.lineSeparator());
        for (ScenarioResult result : results) {
            summary.append(result.scenario).append('=').append(result.passed() ? "PASS" : "FAIL")
                    .append(" duration=").append(result.duration);
            if (result.failure != null) {
                summary.append(" detail=").append(result.failure);
            }
            summary.append(System.lineSeparator());
        }
        writeBestEffort(evidenceDirectory.resolve("summary.txt"), summary.toString());
    }

    private void writeBestEffort(Path path, String content) {
        try {
            Files.createDirectories(path.getParent());
            Files.writeString(path, content + (content.endsWith(System.lineSeparator()) ? "" : System.lineSeparator()),
                    StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // Cleanup and evidence collection must not mask the primary failure.
        }
    }

    private void requireContains(String content, String expected, String message) {
        if (!content.toLowerCase(Locale.ROOT).contains(expected.toLowerCase(Locale.ROOT))) {
            throw new IllegalStateException(message + "; missing marker: " + expected
                    + System.lineSeparator() + content);
        }
    }

    private static String seconds(Instant startedAt) {
        return String.format(Locale.ROOT, "%.1fs", Duration.between(startedAt, Instant.now()).toMillis() / 1000.0);
    }

    private String json(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"")
                .replace("\r", "\\r").replace("\n", "\\n");
    }

    /**
     * In start order: the longest scenario first, so that the others fit beside it, then the one that never
     * waits for its server to boot, so that failed-stop and happy-path do not boot theirs at the same time.
     */
    private enum Scenario {
        FAILED_STOP("failed-stop"),
        NEVER_READY("never-ready"),
        HAPPY_PATH("happy-path");

        private final String id;

        Scenario(String id) {
            this.id = id;
        }
    }

    private enum DockerCall {
        START,
        STOP
    }

    private record ScenarioContext(
            Scenario scenario,
            String project,
            String velocityContainer,
            String backendContainer,
            String socketProxyContainer,
            String faultProxyContainer,
            Path work,
            Path evidence,
            Map<String, String> environment,
            PhaseTimer phases) {
        List<String> containers() {
            return List.of(velocityContainer, backendContainer, socketProxyContainer, faultProxyContainer,
                    serverFilesContainer());
        }

        String serverFilesContainer() {
            return project + "-server-files";
        }

        List<String> networks() {
            return List.of(project + "_minecraft", project + "_autostopper-internal");
        }

        String backendVolume() {
            return project + "_backend-data";
        }

        List<String> volumes() {
            return List.of(backendVolume(), project + "_docker-api-relay");
        }
    }

    private record ScenarioResult(String scenario, Duration duration, Throwable failure) {
        boolean passed() {
            return failure == null;
        }
    }

    /** Names the phases of one scenario, so a slow run shows where its time went. */
    private static final class PhaseTimer {
        private final List<String> finished = new ArrayList<>();
        private String current = "proxy startup";
        private Instant startedAt = Instant.now();

        private void start(String phase) {
            finished.add(current + " " + seconds(startedAt));
            current = phase;
            startedAt = Instant.now();
        }

        private String finish() {
            start("");
            return String.join(", ", finished);
        }
    }

    /** A proxy-stack container exited, so waiting longer cannot succeed. */
    private static final class StackExitedException extends IllegalStateException {
        private static final long serialVersionUID = 1L;

        private StackExitedException(String message) {
            super(message);
        }
    }

    private static final class Deadline {
        private final long finishAt;

        private Deadline(Duration duration) {
            this.finishAt = System.nanoTime() + duration.toNanos();
        }

        private Duration bound(Duration requested) {
            long remaining = finishAt - System.nanoTime();
            if (remaining <= 0) {
                throw new IllegalStateException("Release-candidate E2E exceeded global timeout " + GLOBAL_TIMEOUT);
            }
            Duration remainingDuration = Duration.ofNanos(remaining);
            return requested.compareTo(remainingDuration) < 0 ? requested : remainingDuration;
        }
    }

    @FunctionalInterface
    private interface ThrowingSupplier<T> {
        T get() throws Exception;
    }
}
