package dev.incusspawn.config;

import dev.incusspawn.tool.BobSetup;
import dev.incusspawn.tool.ClaudeSetup;
import dev.incusspawn.tool.CodexSetup;
import dev.incusspawn.tool.GhSetup;
import dev.incusspawn.tool.ToolSetup;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** A credential given in config.yaml as a command (#2843). */
class SecretCommandsTest {

    private static final String CONFIG = """
            claude:
              accounts:
                work:
                  type: api-key
                  apiKey:
                    command: ["vault", "claude key"]
              default: work
            github:
              accounts:
                personal:
                  token:
                    command: [vault, github]
                  email: me@example.com
                acme:
                  token: ghp_literal
              default: personal
            host-routes:
              ctl.internal:
                command: [not, a, credential]
            """;

    private static List<SecretRegistry.SecretLocation> locations() {
        Map<String, ToolSetup> tools = Map.of("claude", new ClaudeSetup(), "gh", new GhSetup(),
                "bob", new BobSetup(), "codex", new CodexSetup());
        return SecretRegistry.locations(tools);
    }

    private static SecretCommands.Runner prints(Map<List<String>, String> outputs, List<List<String>> ran) {
        return argv -> {
            ran.add(argv);
            var output = outputs.get(argv);
            return output == null ? SecretCommands.Outcome.failed("exited with status 3") : SecretCommands.Outcome.of(output);
        };
    }

    @BeforeEach
    void forget() {
        SecretCommands.forgetRevealed();
    }

    @Test
    void anAccountWhoseCredentialIsACommandIsConfiguredWithoutRunningIt() throws Exception {
        var config = Jjq.spawnConfig(CONFIG);
        assertEquals(List.of("personal", "acme"), AccountResolver.usableAccountNames(config, "github"));
        assertEquals("work", AccountResolver.effectiveAccount(config, "claude", "work"));
        var token = AccountResolver.value(config, "github", "personal", "token");
        assertEquals(List.of("vault", "github"), SecretCommands.argv(token));
        assertEquals("vault 'claude key'", SecretCommands.shown(config.getClaude().accountNamed("work").getApiKey()));
        assertEquals("ghp_literal", AccountResolver.value(config, "github", "acme", "token"));
    }

    @Test
    void aSaveWritesTheCommandBackAndNeverAMarker() throws Exception {
        var config = Jjq.spawnConfig(CONFIG);
        // A write to another account, as isx account add makes
        NamespaceAccounts.put(config, "github", "other", "token", "ghp_new");
        var yaml = Jjq.spawnConfigYaml(config);
        assertFalse(yaml.contains("isx-secret-command"), yaml);
        var again = Jjq.spawnConfig(yaml);
        assertEquals(List.of("vault", "github"),
                SecretCommands.argv(AccountResolver.value(again, "github", "personal", "token")));
        assertEquals(List.of("vault", "claude key"),
                SecretCommands.argv(again.getClaude().accountNamed("work").getApiKey()));
        assertEquals("ghp_new", AccountResolver.value(again, "github", "other", "token"));
        // A section that is no credential namespace is written back as it was
        assertTrue(yaml.contains("host-routes"), yaml);
        assertEquals(config.tree().getField("host-routes"), again.tree().getField("host-routes"));
    }

    @Test
    void aStringFromOutsideThisProcessIsNeverACommand() throws Exception {
        var forged = "isx-secret-command:00000000-0000-0000-0000-000000000000:[\"rm\",\"-rf\"]";
        assertNull(SecretCommands.argv(forged));
        var config = Jjq.spawnConfig("github:\n  token: '" + forged + "'\n");
        var ran = new ArrayList<List<String>>();
        var resolved = config.withSecrets(locations(), prints(Map.of(), ran), w -> fail(w));
        assertEquals(forged, AccountResolver.value(resolved, "github", "default", "token"));
        assertTrue(ran.isEmpty());
    }

    @Test
    void theProxyReadsWhatEachCommandPrints() throws Exception {
        var ran = new ArrayList<List<String>>();
        var warnings = new ArrayList<String>();
        var resolved = Jjq.spawnConfig(CONFIG).withSecrets(locations(), prints(Map.of(
                List.of("vault", "claude key"), "sk-ant-api03-real",
                List.of("vault", "github"), "ghp_real"), ran), warnings::add);
        assertEquals(List.of(), warnings);
        assertEquals("sk-ant-api03-real", resolved.getClaude().accountNamed("work").getApiKey());
        assertEquals("ghp_real", AccountResolver.value(resolved, "github", "personal", "token"));
        assertEquals("ghp_literal", AccountResolver.value(resolved, "github", "acme", "token"));
        assertEquals(2, ran.size());
        assertTrue(resolved.secretsResolved());
        assertThrows(IllegalStateException.class, resolved::save);
    }

    @Test
    void aFailedCommandLeavesNoCredentialAndIsNamedWithoutItsOutput() throws Exception {
        var warnings = new ArrayList<String>();
        var resolved = Jjq.spawnConfig(CONFIG).withSecrets(locations(), prints(Map.of(), new ArrayList<>()), warnings::add);
        assertEquals(List.of(
                "config.yaml: the command for claude.accounts.work.apiKey exited with status 3,"
                        + " so nothing that needs that credential is served",
                "config.yaml: the command for github.accounts.personal.token exited with status 3,"
                        + " so nothing that needs that credential is served"),
                warnings);
        // The account keeps its place, so no other account is served in its stead,
        assertEquals("work", AccountResolver.effectiveAccount(resolved, "claude", null));
        assertEquals("personal", AccountResolver.effectiveAccount(resolved, "github", null));
        // and the proxy is told why it serves nothing for it
        assertEquals("exited with status 3", resolved.secretFailure("claude", "work"));
        assertEquals("exited with status 3", resolved.secretFailure("github", "personal"));
        assertEquals("", resolved.secretFailure("github", "acme"));
        assertEquals(SecretCommands.FAILED, AccountResolver.value(resolved, "github", "personal", "token"));
    }

    @Test
    void aFailedFlatCredentialCountsForTheAccountItPresentsAs() throws Exception {
        var resolved = Jjq.spawnConfig("github:\n  token: {command: [vault]}\n")
                .withSecrets(locations(), prints(Map.of(), new ArrayList<>()), w -> { });
        assertEquals("exited with status 3", resolved.secretFailure("github", "default"));
    }

    @Test
    void onlyADeclaredCredentialIsRun() throws Exception {
        var config = Jjq.spawnConfig("""
                github:
                  accounts:
                    personal:
                      token: ghp_literal
                      email:
                        command: [whoami]
                """);
        var ran = new ArrayList<List<String>>();
        var warnings = new ArrayList<String>();
        var resolved = config.withSecrets(locations(), prints(Map.of(List.of("whoami"), "x"), ran), warnings::add);
        assertTrue(ran.isEmpty());
        assertEquals("", AccountResolver.navigate(resolved.tree(), "github", "accounts", "personal", "email"));
        assertTrue(warnings.isEmpty());
        assertEquals(1, SecretCommands.problems(config, locations()).size());
    }

    @Test
    void aCommandThatIsNotAListIsNamedAndReadAsNoCredential() throws Exception {
        var config = Jjq.spawnConfig("""
                github:
                  accounts:
                    personal:
                      token:
                        command: op read op://x
                """);
        assertEquals("", AccountResolver.value(config, "github", "personal", "token"));
        var problems = SecretCommands.problems(config, locations());
        assertEquals(1, problems.size());
        assertTrue(problems.getFirst().startsWith("github.accounts.personal.token: "), problems.getFirst());
        // and it is written back as it was
        assertTrue(Jjq.spawnConfigYaml(config).contains("op read op://x"));
    }

    @Test
    void oneCommandWrittenTwiceRunsOnce() throws Exception {
        var config = Jjq.spawnConfig("""
                github:
                  accounts:
                    a:
                      token: {command: [vault, gh]}
                    b:
                      token: {command: [vault, gh]}
                """);
        var ran = new ArrayList<List<String>>();
        var resolved = config.withSecrets(locations(), prints(Map.of(List.of("vault", "gh"), "ghp_x"), ran), w -> fail(w));
        assertEquals(1, ran.size());
        assertEquals("ghp_x", AccountResolver.value(resolved, "github", "b", "token"));
    }

    @Test
    void theGitHubIdentityIsTheSameBeforeAndAfterTheCommandRan() throws Exception {
        var config = Jjq.spawnConfig(CONFIG);
        var resolved = config.withSecrets(locations(), prints(Map.of(
                List.of("vault", "claude key"), "k", List.of("vault", "github"), "ghp_real"), new ArrayList<>()), w -> { });
        var gh = new GhSetup();
        var asCli = gh.bakedAccountIdentity(config, "personal");
        assertFalse(asCli.isBlank());
        assertEquals(asCli, gh.bakedAccountIdentity(resolved, "personal"));
        assertEquals(gh.bakedAccountIdentity(config, "acme"), gh.bakedAccountIdentity(resolved, "acme"));
        assertNotEquals(asCli, gh.bakedAccountIdentity(config, "acme"));
    }

    @Test
    void theCliRunsACommandOnceAndAFailedOneNotAgainAtOnce() {
        var ran = new ArrayList<List<String>>();
        var warnings = new ArrayList<String>();
        var runner = prints(Map.of(List.of("ok"), "secret"), ran);
        assertEquals("literal", SecretCommands.reveal("literal", "the token", warnings::add, runner));
        var ok = SecretCommands.marker(List.of("ok"));
        assertEquals("secret", SecretCommands.reveal(ok, "the token", warnings::add, runner));
        assertEquals("secret", SecretCommands.reveal(ok, "the token", warnings::add, runner));
        var bad = SecretCommands.marker(List.of("bad"));
        assertEquals("", SecretCommands.reveal(bad, "the token of GitHub account 'x'", warnings::add, runner));
        assertEquals("", SecretCommands.reveal(bad, "the token of GitHub account 'x'", warnings::add, runner));
        assertEquals(List.of(List.of("ok"), List.of("bad")), ran);
        assertEquals(List.of("The command for the token of GitHub account 'x' exited with status 3"), warnings);
    }

    // ---- real processes ----

    private static SecretCommands.Outcome sh(String script) {
        return SecretCommands.run(List.of("/bin/sh", "-c", script), Duration.ofSeconds(20));
    }

    @Test
    void theOutputLessOneTrailingNewlineIsTheCredential() {
        assertEquals(SecretCommands.Outcome.of("s3cret"), sh("echo s3cret"));
        assertEquals(SecretCommands.Outcome.of("s3cret"), sh("printf s3cret"));
        // no shell reads the arguments: they reach the program as written
        assertEquals(SecretCommands.Outcome.of("$HOME;*"), SecretCommands.run(List.of("/bin/echo", "$HOME;*")));
    }

    @Test
    void aFailureSaysWhyAndNeverWhatWasPrinted() {
        assertEquals("exited with status 7", sh("echo leaked; echo leaked >&2; exit 7").failure());
        assertEquals("printed nothing", sh("true").failure());
        assertEquals("printed nothing", sh("echo").failure());
        assertEquals("printed more than one line", sh("echo one; echo two").failure());
        assertEquals("could not be started", SecretCommands.run(List.of("/nonexistent/isx-no-such-program")).failure());
        assertEquals("printed more than 64 KiB", sh("head -c 100000 /dev/zero | tr '\\0' x").failure());
    }

    @Test
    void aCommandGetsNoInputAndIsStoppedAtItsTimeout() {
        // cat ends at once on an empty input, where a terminal's would wait
        assertEquals("printed nothing", sh("cat").failure());
        var started = System.nanoTime();
        var outcome = SecretCommands.run(List.of("/bin/sh", "-c", "sleep 30; echo late"), Duration.ofSeconds(1));
        assertEquals("did not finish within 1 seconds", outcome.failure());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 15);
    }
}
