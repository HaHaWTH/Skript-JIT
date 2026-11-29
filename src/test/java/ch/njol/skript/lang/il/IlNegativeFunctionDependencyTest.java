package ch.njol.skript.lang.il;

import ch.njol.skript.ScriptLoader;
import ch.njol.skript.Skript;
import ch.njol.skript.lang.Effect;
import ch.njol.skript.lang.Expression;
import ch.njol.skript.lang.ParseContext;
import ch.njol.skript.lang.SkriptParser;
import ch.njol.skript.log.SkriptLogger;
import ch.njol.skript.test.runner.SkriptJUnitTest;
import ch.njol.util.Kleenean;
import ch.njol.util.OpenCloseable;
import org.bukkit.event.Event;
import org.jetbrains.annotations.Nullable;
import org.junit.BeforeClass;
import org.junit.Test;
import org.skriptlang.skript.addon.SkriptAddon;
import org.skriptlang.skript.docs.Origin;
import org.skriptlang.skript.lang.script.Script;
import org.skriptlang.skript.registration.SyntaxInfo;
import org.skriptlang.skript.registration.SyntaxRegistry;
import org.skriptlang.skript.util.Priority;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeFalse;

public class IlNegativeFunctionDependencyTest extends SkriptJUnitTest {

	private static final String PREFIX = "il negative function lookup ";
	private static SkriptAddon addon;

	@BeforeClass
	public static void registerTestAddon() {
		addon = Skript.instance().registerAddon(IlNegativeFunctionDependencyTest.class, "Skript IL Negative Lookup Tests");
	}

	@Test
	public void reparsesTheWinningSyntaxAfterALosingCandidateCanResolveItsFunction() throws IOException {
		assumeFalse("The fixture loads scripts synchronously", ScriptLoader.isAsync());
		Path directory = Files.createTempDirectory(Skript.getInstance().getScriptsFolder().toPath(), "il-negative-function-");
		File canonicalDirectory = directory.toFile().getCanonicalFile();
		Path caller = directory.resolve("caller.sk");
		Path provider = directory.resolve("provider.sk");
		String name = "il_negative_" + UUID.randomUUID().toString().replace("-", "");
		String line = PREFIX + name + "()";
		String source = "on load:\n\t" + line + "\n";
		List<String> calls = new ArrayList<>();
		List<Path> generatedCaches = new ArrayList<>();
		var registry = addon.syntaxRegistry();
		var origin = Origin.of(addon);
		var preferred = SyntaxInfo.builder(Probe.class).origin(origin).priority(SyntaxInfo.SIMPLE)
			.supplier(() -> new Probe("preferred", calls)).addPattern(PREFIX + "%number%").build();
		var fallback = SyntaxInfo.builder(Probe.class).origin(origin).priority(Priority.after(SyntaxInfo.SIMPLE))
			.supplier(() -> new Probe("fallback", calls)).addPattern(PREFIX + "<.+>").build();

		IlManager.setEnabledOverride(true);
		try {
			registry.register(SyntaxRegistry.EFFECT, preferred);
			registry.register(SyntaxRegistry.EFFECT, fallback);
			Files.writeString(caller, source);
			Script script = loadAndCheck(caller, calls, List.of("fallback-init", "fallback"), 0);
			Path callerCache = cacheFile(script);
			generatedCaches.add(callerCache);
			assertRecordedMiss(script, callerCache, line, name);
			ScriptLoader.unloadScript(script);

			script = loadAndCheck(caller, calls, List.of("fallback-init", "fallback"), 1);
			ScriptLoader.unloadScript(script);

			Files.writeString(provider, "function " + name + "() :: number:\n\treturn 23\n");
			generatedCaches.add(cacheFile(load(provider)));
			var selected = List.of("preferred-init", "preferred 23");
			script = loadAndCheck(caller, calls, selected, 0);
			ScriptLoader.unloadScript(script);
			loadAndCheck(caller, calls, selected, 1);
			assertEquals(source, Files.readString(caller));
		} finally {
			for (Script script : ScriptLoader.getLoadedScripts()) {
				File file = script.getConfig().getFile();
				if (file != null && canonicalDirectory.equals(file.getParentFile())) {
					ScriptLoader.unloadScript(script);
				}
			}
			registry.unregister(SyntaxRegistry.EFFECT, fallback);
			registry.unregister(SyntaxRegistry.EFFECT, preferred);
			IlManager.setEnabledOverride(null);
			for (Path cache : generatedCaches) {
				Files.deleteIfExists(cache);
			}
			Files.deleteIfExists(caller);
			Files.deleteIfExists(provider);
			Files.delete(directory);
		}
	}

	private static void assertRecordedMiss(Script script, Path cacheFile, String line, String name) {
		var entries = IlFile.load(cacheFile.toFile(), script.getConfig().getSourceHash(), IlManager.environmentFingerprint());
		assertNotNull(entries);
		String key = IlManager.cacheKey(IlManager.Site.STATEMENT_SIMPLE, 2, line, SkriptParser.ALL_FLAGS, ParseContext.DEFAULT.ordinal());
		var entry = entries.get(key);
		assertNotNull(entry);
		assertEquals(IlManager.STATE_NODE, entry.state());
		var missing = IlFunctionDependencies.describe(script.getConfig().getFileName(), name, Set.of());
		assertNotNull(missing);
		assertTrue("The fallback syntax's cache entry must include the earlier candidate's failed function lookup",
			entry.functions().contains(missing));
	}

	private static Script loadAndCheck(Path path, List<String> calls, List<String> expected, long expectedReplays) throws IOException {
		calls.clear();
		long before = IlManager.stats().replays();
		Script script = load(path);
		assertEquals(expected, calls);
		assertEquals(expectedReplays, IlManager.stats().replays() - before);
		return script;
	}

	private static Script load(Path path) throws IOException {
		File file = path.toFile().getCanonicalFile();
		try (var log = SkriptLogger.startRetainingLog()) {
			ScriptLoader.loadScripts(file, OpenCloseable.EMPTY).join();
			assertFalse(log.getLog().toString(), log.hasErrors());
		}
		return ScriptLoader.getLoadedScripts().stream().filter(script -> file.equals(script.getConfig().getFile()))
			.findFirst().orElseThrow(() -> new AssertionError("Fixture was not loaded: " + file));
	}

	private static Path cacheFile(Script script) throws IOException {
		String hash = script.getConfig().getSourceHash();
		Path directory = IlManager.cacheDirectory();
		assertNotNull(hash);
		assertNotNull(directory);
		try (var paths = Files.list(directory)) {
			var matches = paths.filter(path -> path.getFileName().toString().startsWith(hash + "-")).toList();
			assertEquals("The fixture has exactly one cache image", 1, matches.size());
			return matches.getFirst();
		}
	}

	public static final class Probe extends Effect {
		private final String role;
		private final List<String> calls;
		private @Nullable Expression<?> argument;

		private Probe(String role, List<String> calls) {
			this.role = role;
			this.calls = calls;
		}

		@Override
		public boolean init(Expression<?>[] expressions, int matchedPattern, Kleenean isDelayed, SkriptParser.ParseResult result) {
			argument = expressions.length == 0 ? null : expressions[0];
			calls.add(role + "-init");
			return true;
		}

		@Override
		protected void execute(Event event) {
			calls.add(argument == null ? role : role + " " + argument.getSingle(event));
		}

		@Override
		public String toString(@Nullable Event event, boolean debug) {
			return role;
		}
	}
}
