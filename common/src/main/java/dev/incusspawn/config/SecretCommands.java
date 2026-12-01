package dev.incusspawn.config;

import dev.incusspawn.RuntimeConstants;
import io.hyperfoil.tools.jjq.value.JqArray;
import io.hyperfoil.tools.jjq.value.JqObject;
import io.hyperfoil.tools.jjq.value.JqString;
import io.hyperfoil.tools.jjq.value.JqValue;
import io.hyperfoil.tools.jjq.value.JqValues;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * A credential given in {@code config.yaml} as a command that prints it, so the secret itself
 * stays in a password manager or the desktop keyring (#2843):
 *
 * <pre>
 * github:
 *   accounts:
 *     personal:
 *       token:
 *         command: ["op", "read", "op://Private/GitHub isx/token"]
 * </pre>
 *
 * <h3>How it travels through isx</h3>
 * {@link #lift} replaces each such entry with a <em>marker</em> string when the file is read, and
 * {@link #lower} writes the entry back on save. In between, every reader and writer of the
 * configuration carries the marker as it carries a literal credential: an account holding one is
 * configured, complete and listed, and a save that leaves it alone keeps the command. Nothing has
 * to know the shape but this class.
 *
 * <p>A marker is not a credential. The few places that send one, the proxy on each read of the
 * file ({@link #resolve}) and the CLI's own requests ({@link #reveal}), swap it for what the
 * command prints, and only where a tool declares that key {@code secret: true}
 * ({@link SecretRegistry}). A command that fails leaves the key empty, so the account is
 * incomplete and a pin to it is refused, as for any account missing its credential.
 *
 * <p>A marker holds a random value of this process, so no string from outside it, such as a key
 * a person pastes or one read from the environment, is ever taken for a command and run.
 * Only {@code config.yaml} is lifted: a template or a tool definition cannot give a command.
 */
public final class SecretCommands {

    /** The one key of an entry that gives a credential as a command. */
    public static final String KEY = "command";

    /** How long a command may take: a vault may be waiting for a person to unlock it. */
    public static final Duration TIMEOUT = Duration.ofSeconds(30);

    /** More than any credential, and little enough to hold whatever a wrong command prints. */
    static final int MAX_OUTPUT = 64 * 1024;

    /** How long the CLI waits before it runs a command that failed again. */
    private static final long RETRY_FAILED_AFTER_NANOS = TimeUnit.SECONDS.toNanos(60);

    private static final String PREFIX = "isx-secret-command:";

    /** The typed credential namespaces; every key that is no section of {@link SpawnConfig#KEYS} is one too. */
    private static final Set<String> TYPED_NAMESPACES = Set.of("claude", "github", "openai", "bob");

    private SecretCommands() {}

    // ---- The marker ----

    private static String markerPrefix() {
        return PREFIX + RuntimeConstants.SECRET_COMMAND_NONCE + ":";
    }

    /** The marker standing for {@code argv} in this process. */
    public static String marker(List<String> argv) {
        return markerPrefix() + json(argv);
    }

    /** Whether {@code value} stands for a command, as only {@link #lift} or {@link #marker} makes one. */
    public static boolean isCommand(String value) {
        return argv(value) != null;
    }

    /** The command {@code value} stands for, or null when it is anything else. */
    public static List<String> argv(String value) {
        // The cheap test first: nearly every value asked about is a literal
        if (value == null || !value.startsWith(PREFIX)) return null;
        var prefix = markerPrefix();
        if (!value.startsWith(prefix)) return null;
        try {
            var parsed = JqValues.parseStrict(value.substring(prefix.length()));
            if (!(parsed instanceof JqArray array) || array.size() == 0) return null;
            var argv = new ArrayList<String>(array.size());
            for (int i = 0; i < array.size(); i++) argv.add(array.getElement(i).asText());
            return List.copyOf(argv);
        } catch (RuntimeException notOurs) {
            return null;
        }
    }

    /** The command line of a marker for a person to read; it is no secret. */
    public static String shown(String value) {
        var argv = argv(value);
        if (argv == null) return "";
        var line = new StringBuilder();
        for (var arg : argv) {
            if (!line.isEmpty()) line.append(' ');
            var plain = !arg.isEmpty() && arg.chars().noneMatch(c -> Character.isWhitespace(c) || c == '"' || c == '\'');
            line.append(plain ? arg : "'" + arg.replace("'", "'\\''") + "'");
        }
        return dev.incusspawn.util.OutputFormat.oneLine(line.toString());
    }

    private static String json(List<String> argv) {
        var array = JqArray.arrayBuilder();
        argv.forEach(arg -> array.add(JqString.of(arg)));
        return array.build().toJsonString();
    }

    /**
     * What stands for a marker where a credential is hashed to tell one from another, such as a
     * baked identity: the command line, which every isx process reads the same, while the marker
     * differs between them.
     */
    private static String material(String marker) {
        return KEY + "\0" + json(argv(marker));
    }

    // ---- config.yaml to markers and back ----

    /**
     * {@code config} as read from config.yaml, each command entry of a credential namespace
     * replaced by its marker. An entry of any other shape is left as it is, so it reads as no
     * value, and {@link #problems} names it.
     */
    static JqValue lift(JqValue config) {
        if (!(config instanceof JqObject root)) return config;
        return rebuild(root, (key, value) -> isNamespace(key) ? liftNode(value) : value);
    }

    private static boolean isNamespace(String topLevelKey) {
        return TYPED_NAMESPACES.contains(topLevelKey) || !SpawnConfig.KEYS.contains(topLevelKey);
    }

    private static JqValue liftNode(JqValue node) {
        if (node instanceof JqObject object) {
            var argv = commandOf(object);
            if (argv != null) return JqString.of(marker(argv));
            return rebuild(object, (key, value) -> liftNode(value));
        }
        if (node instanceof JqArray array) return rebuild(array, SecretCommands::liftNode);
        return node;
    }

    /** The command of {@code {command: [program, argument...]}}, or null for any other mapping. */
    private static List<String> commandOf(JqObject object) {
        if (object.size() != 1 || !(object.getField(KEY) instanceof JqArray array) || array.size() == 0) return null;
        var argv = new ArrayList<String>(array.size());
        for (int i = 0; i < array.size(); i++) {
            var element = array.getElement(i);
            if (element == null || element.isNull() || element.isContainer()) return null;
            argv.add(Jjq.text(element));
        }
        return argv.getFirst().isBlank() ? null : argv;
    }

    /** {@code config} as saved to config.yaml: each marker written as the command entry it stands for. */
    static JqValue lower(JqValue config) {
        if (config instanceof JqObject object) return rebuild(object, (key, value) -> lower(value));
        if (config instanceof JqArray array) return rebuild(array, SecretCommands::lower);
        if (config != null && config.isString()) {
            var argv = argv(config.asText());
            if (argv != null) {
                var list = JqArray.arrayBuilder();
                argv.forEach(arg -> list.add(JqString.of(arg)));
                return JqObject.builder(1).put(KEY, list.build()).build();
            }
        }
        return config;
    }

    /** Whether {@code config} holds a marker anywhere. */
    static boolean holdsCommand(JqValue config) {
        if (config instanceof JqObject object) {
            for (var key : object.keys()) if (holdsCommand(object.getField(key))) return true;
            return false;
        }
        if (config instanceof JqArray array) {
            for (int i = 0; i < array.size(); i++) if (holdsCommand(array.getElement(i))) return true;
            return false;
        }
        return config != null && config.isString() && isCommand(config.asText());
    }

    private interface Child {
        JqValue of(String key, JqValue value);
    }

    /** {@code object} with each value replaced, or itself when none changed. */
    private static JqValue rebuild(JqObject object, Child child) {
        var builder = JqObject.builder(object.size());
        var changed = false;
        for (var key : object.keys()) {
            var value = object.getField(key);
            var next = child.of(key, value);
            changed |= next != value;
            builder.put(key, next);
        }
        return changed ? builder.build() : object;
    }

    private static JqValue rebuild(JqArray array, java.util.function.UnaryOperator<JqValue> child) {
        var builder = JqArray.arrayBuilder();
        var changed = false;
        for (int i = 0; i < array.size(); i++) {
            var value = array.getElement(i);
            var next = child.apply(value);
            changed |= next != value;
            builder.add(next);
        }
        return changed ? builder.build() : array;
    }

    // ---- Running a command ----

    /** What a command gave: the credential, or why there is none, which never quotes its output. */
    public record Outcome(String value, String failure) {
        static Outcome of(String value) { return new Outcome(value, ""); }
        static Outcome failed(String why) { return new Outcome("", why); }
        public boolean ok() { return failure.isEmpty(); }
    }

    /** Runs a command; tests give one that starts no process. */
    public interface Runner {
        Outcome run(List<String> argv);
    }

    /** {@link #run(List, Duration)} within {@link #TIMEOUT}. */
    public static Outcome run(List<String> argv) {
        return run(argv, TIMEOUT);
    }

    /**
     * Run {@code argv} as it is written, with no shell, no input and its error output discarded,
     * and take what it prints, less one trailing newline, as the credential. Anything but one
     * non-empty line from a command that exits with 0 in time is a failure.
     */
    public static Outcome run(List<String> argv, Duration timeout) {
        Process process;
        try {
            process = new ProcessBuilder(argv)
                    .redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")))
                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                    .start();
        } catch (IOException | RuntimeException e) {
            return Outcome.failed("could not be started");
        }
        var output = new ByteArrayOutputStream();
        var tooMuch = new boolean[1];
        var reader = Thread.ofPlatform().daemon().name("isx-secret-command").start(() -> {
            var buffer = new byte[4096];
            try (var in = process.getInputStream()) {
                for (int n; (n = in.read(buffer)) >= 0; ) {
                    synchronized (output) {
                        if (output.size() + n > MAX_OUTPUT) tooMuch[0] = true;
                        else output.write(buffer, 0, n);
                    }
                }
            } catch (IOException closed) {
                // the process was stopped, or its output closed under the read
            }
        });
        try {
            if (!process.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) {
                return Outcome.failed("did not finish within " + timeout.toSeconds() + " seconds");
            }
            // A child the command left behind may hold its output open: do not wait for that one
            reader.join(TimeUnit.SECONDS.toMillis(2));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Outcome.failed("was interrupted");
        } finally {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
        }
        if (process.exitValue() != 0) return Outcome.failed("exited with status " + process.exitValue());
        if (reader.isAlive()) return Outcome.failed("left its output open");
        byte[] bytes;
        synchronized (output) {
            if (tooMuch[0]) return Outcome.failed("printed more than " + MAX_OUTPUT / 1024 + " KiB");
            bytes = output.toByteArray();
        }
        var text = new String(bytes, StandardCharsets.UTF_8);
        if (text.endsWith("\n")) text = text.substring(0, text.length() - (text.endsWith("\r\n") ? 2 : 1));
        if (text.isBlank()) return Outcome.failed("printed nothing");
        if (text.indexOf('\n') >= 0 || text.indexOf('\r') >= 0) return Outcome.failed("printed more than one line");
        return Outcome.of(text);
    }

    // ---- The proxy's read: every command of the file ----

    /** A configuration's commands run: the tree holding what they printed, and where each one was. */
    record Resolved(JqValue tree, Map<String, String> sources, Map<String, String> failures) {}

    /**
     * What a credential reads as after its command failed. It is no credential, and it is not
     * empty: an empty key would make the account incomplete, and a namespace whose default is
     * incomplete serves its next account, so a locked vault would move every unpinned instance to
     * another account. The account keeps its place, and the proxy refuses what would spend it
     * ({@link SpawnConfig#secretFailure}).
     */
    public static final String FAILED = "isx-secret-command-failed";

    /**
     * {@code config} with every marker replaced: by what its command prints where a tool declares
     * the key a secret, and by nothing anywhere else, since only a credential may be a command
     * ({@link #problems} names such an entry).
     * A command written at several places runs once. Each failure is said through {@code warn},
     * with the place and why, never with what the command printed.
     */
    static Resolved resolve(JqValue config, Collection<SecretRegistry.SecretLocation> locations,
                            Runner runner, Consumer<String> warn) {
        var declared = declaredLeaves(locations);
        var outcomes = new HashMap<List<String>, Outcome>();
        var sources = new LinkedHashMap<String, String>();
        var failures = new LinkedHashMap<String, String>();
        var tree = resolveNode(config, new ArrayList<>(), declared, runner, warn, outcomes, sources, failures);
        return new Resolved(tree, sources, failures);
    }

    private static JqValue resolveNode(JqValue node, List<Object> at, Set<String> declared, Runner runner,
                                       Consumer<String> warn, Map<List<String>, Outcome> outcomes,
                                       Map<String, String> sources, Map<String, String> failures) {
        if (node instanceof JqObject object) {
            return rebuild(object, (key, value) -> {
                at.add(key);
                var next = resolveNode(value, at, declared, runner, warn, outcomes, sources, failures);
                at.removeLast();
                return next;
            });
        }
        if (node instanceof JqArray array) {
            var index = new int[1];
            return rebuild(array, value -> {
                at.add(index[0]++);
                var next = resolveNode(value, at, declared, runner, warn, outcomes, sources, failures);
                at.removeLast();
                return next;
            });
        }
        if (node == null || !node.isString()) return node;
        var argv = argv(node.asText());
        if (argv == null) return node;
        // Only a credential may be a command: problems() names this one
        if (!declared.contains(leafKey(at))) return JqString.of("");
        sources.put(sourceKey(at), node.asText());
        var outcome = outcomes.computeIfAbsent(argv, runner::run);
        if (outcome.ok()) return JqString.of(outcome.value());
        warn.accept("config.yaml: the command for " + SecretRedactor.label(at) + " " + outcome.failure()
                + ", so nothing that needs that credential is served");
        failures.putIfAbsent(failureKey(String.valueOf(at.getFirst()), accountAt(at)), outcome.failure());
        return JqString.of(FAILED);
    }

    /** The account a path is under, or {@code ""} for a key of the namespace itself. */
    private static String accountAt(List<Object> at) {
        return at.size() > 3 && AccountResolver.ACCOUNTS_KEY.equals(at.get(1)) ? String.valueOf(at.get(2)) : "";
    }

    static String failureKey(String namespace, String account) {
        return namespace + "\0" + account;
    }

    /** {@code namespace\0leaf} of every declared secret: a declared leaf holds anywhere under its namespace. */
    private static Set<String> declaredLeaves(Collection<SecretRegistry.SecretLocation> locations) {
        var declared = new HashSet<String>();
        for (var location : locations) {
            var path = location.path();
            int first = path.indexOf('.');
            int last = path.lastIndexOf('.');
            if (first > 0) declared.add(path.substring(0, first) + "\0" + path.substring(last + 1));
        }
        return declared;
    }

    private static String leafKey(List<Object> at) {
        return at.size() >= 2 && at.getFirst() instanceof String namespace && at.getLast() instanceof String leaf
                ? namespace + "\0" + leaf : "";
    }

    private static String sourceKey(List<?> at) {
        var key = new StringBuilder();
        for (var segment : at) key.append(segment).append('\0');
        return key.toString();
    }

    /**
     * What is wrong with the command entries of {@code config}, one line each: an entry under a
     * key no tool declares a credential, and a {@code command:} that is not a list of the program
     * and its arguments. Runs nothing.
     */
    public static List<String> problems(SpawnConfig config, Collection<SecretRegistry.SecretLocation> locations) {
        var problems = new ArrayList<String>();
        var declared = declaredLeaves(locations);
        var tree = config.tree();
        if (tree instanceof JqObject root) {
            for (var key : root.keys()) {
                if (!isNamespace(key)) continue;
                var at = new ArrayList<Object>(List.of(key));
                collectProblems(root.getField(key), at, declared, problems);
            }
        }
        return problems;
    }

    private static void collectProblems(JqValue node, List<Object> at, Set<String> declared, List<String> problems) {
        if (node instanceof JqObject object) {
            if (declared.contains(leafKey(at)) && object.keys().contains(KEY)) {
                problems.add(SecretRedactor.label(at) + ": a credential given as a command is written as"
                        + " 'command:' alone, holding a list of the program and its arguments");
                return;
            }
            for (var key : object.keys()) {
                at.add(key);
                collectProblems(object.getField(key), at, declared, problems);
                at.removeLast();
            }
        } else if (node instanceof JqArray array) {
            for (int i = 0; i < array.size(); i++) {
                at.add(i);
                collectProblems(array.getElement(i), at, declared, problems);
                at.removeLast();
            }
        } else if (node != null && node.isString() && isCommand(node.asText()) && !declared.contains(leafKey(at))) {
            problems.add(SecretRedactor.label(at) + " is given as a command, but no tool declares it a credential,"
                    + " so the command is never run");
        }
    }

    // ---- The CLI's reads: one credential ----

    private record Kept(Outcome outcome, long at) {}

    /** What each command gave this process, so a screen that refreshes does not run it again. */
    private static final Map<List<String>, Kept> KEPT = new ConcurrentHashMap<>();

    /** {@link #reveal(String, String, Consumer, Runner)} with {@link #run(List)}. */
    public static String reveal(String value, String what, Consumer<String> warn) {
        return reveal(value, what, warn, SecretCommands::run);
    }

    /**
     * A credential the caller read from the configuration and is about to send: {@code value}
     * itself, or what its command prints when it is a marker, and {@code ""} when that fails,
     * said through {@code warn} with {@code what} ("the token of GitHub account 'work'").
     *
     * <p>This process runs each command once and keeps what it printed; one that failed is run
     * again only after a minute, so a locked vault is not asked on every refresh.
     * Call it only for a key a tool declares a credential.
     */
    public static String reveal(String value, String what, Consumer<String> warn, Runner runner) {
        var argv = argv(value);
        if (argv == null) return value;
        var kept = KEPT.get(argv);
        if (kept != null && (kept.outcome().ok() || System.nanoTime() - kept.at() < RETRY_FAILED_AFTER_NANOS)) {
            return kept.outcome().value();
        }
        var outcome = runner.run(argv);
        KEPT.put(argv, new Kept(outcome, System.nanoTime()));
        if (!outcome.ok()) warn.accept("The command for " + what + " " + outcome.failure());
        return outcome.value();
    }

    /** Forgets what {@link #reveal} kept; for tests. */
    static void forgetRevealed() {
        KEPT.clear();
    }

    /**
     * What stands for {@code key} of an account where the credential is hashed to tell one from
     * another: the value, or the command line when it is given as a command. The CLI, which holds
     * the marker, and the proxy, which holds what the command printed, get the same answer.
     */
    public static String fingerprintMaterial(SpawnConfig config, String namespace, String account, String key) {
        var tree = config.tree();
        var own = AccountResolver.accountSegments(namespace, account == null ? "" : account, key);
        var at = List.of(own);
        var value = account == null || account.isBlank() || AccountResolver.INHERIT.equals(account)
                ? "" : AccountResolver.navigate(tree, own);
        if (value.isBlank()) {
            // As AccountResolver.value: an account without the key reads the flat one
            var flat = new ArrayList<String>(List.of(namespace));
            flat.addAll(at.subList(3, at.size()));
            at = flat;
            value = AccountResolver.value(tree, namespace, account, key);
        }
        if (isCommand(value)) return material(value);
        var source = config.secretSources().get(sourceKey(at));
        return source != null ? material(source) : value;
    }
}
