package ch.njol.skript.lang.il;

import ch.njol.skript.lang.function.FunctionRegistry;
import ch.njol.skript.lang.function.Signature;
import ch.njol.skript.lang.util.SimpleLiteral;
import ch.njol.skript.test.runner.SkriptJUnitTest;
import org.junit.Test;
import org.skriptlang.skript.common.function.Parameter;
import org.skriptlang.skript.common.function.Parameter.Modifier;
import org.skriptlang.skript.common.function.Parameters;
import org.skriptlang.skript.common.function.ScriptParameter;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

public class IlFunctionDependenciesTest extends SkriptJUnitTest {

	@Test
	public void fingerprintsCandidateShapeWithoutObjectIdentityOrIterationOrder() {
		String name = "ilProbe";
		Signature<?> numbers = signature("numbers.sk", name, false, Long.class, optionalNumber(1L));
		Signature<?> words = signature("words.sk", name, false, String.class, new ScriptParameter<>("word", String.class));
		var candidates = new LinkedHashSet<>(List.of(numbers, words));
		var lookup = IlFunctionDependencies.describe("caller.sk", name, candidates);
		assertNotNull(lookup);

		Signature<?> sameShape = signature("numbers.sk", name, false, Long.class, optionalNumber(1L));
		assertEquals(lookup, IlFunctionDependencies.describe("caller.sk", name, new LinkedHashSet<>(List.of(words, sameShape))));

		for (Signature<?> changed : List.of(
			signature("new-provider.sk", name, false, Long.class, optionalNumber(1L)),
			signature("numbers.sk", name, false, Long[].class, optionalNumber(1L)),
			signature("numbers.sk", name, false, Long.class, optionalNumber(2L)),
			signature("numbers.sk", name, false, Long.class, new ScriptParameter<>("renamed", Long.class)))) {
			var changedLookup = IlFunctionDependencies.describe("caller.sk", name, Set.of(changed, words));
			assertNotNull(changedLookup);
			assertNotEquals(lookup.fingerprint(), changedLookup.fingerprint());
		}
	}

	@Test
	public void comparesTheVisibleLocalAndGlobalCandidateSet() {
		var registry = FunctionRegistry.getRegistry();
		String caller = "il-caller-" + UUID.randomUUID() + ".sk";
		String name = "ilProbe" + UUID.randomUUID().toString().replace("-", "");
		Signature<?> global = signature("provider.sk", name, false, Long.class);
		Signature<?> local = signature(caller, name, true, Long.class);
		var noCandidates = IlFunctionDependencies.describe(caller, name, registry.getSignatures(caller, name));
		assertNotNull(noCandidates);

		registry.register(null, global);
		try {
			assertFalse(IlFunctionDependencies.matches(noCandidates));
			var globalCandidates = IlFunctionDependencies.describe(caller, name, registry.getSignatures(caller, name));
			assertNotNull(globalCandidates);
			assertTrue(IlFunctionDependencies.matches(globalCandidates));

			registry.register(caller, local);
			try {
				assertEquals(Set.of(local), registry.getSignatures(caller, name));
				assertFalse(IlFunctionDependencies.matches(globalCandidates));
			} finally {
				registry.remove(local);
			}
			assertTrue(IlFunctionDependencies.matches(globalCandidates));
		} finally {
			registry.remove(global);
		}
		assertTrue(IlFunctionDependencies.matches(noCandidates));
	}

	@Test
	public void leavesUnprovenDefaultsAndModifiersUncacheable() {
		String name = "ilProbe";
		var defaultValue = new SimpleLiteral<>(1L, false) {
			@Override
			public Long[] getArray() {
				throw new AssertionError("Fingerprinting must not evaluate an unknown default");
			}
		};
		var dynamicDefault = new ScriptParameter<>("value", Long.class, defaultValue, Modifier.OPTIONAL);
		var unknownModifier = new ScriptParameter<>("value", Long.class, Modifier.of());
		assertNull(IlFunctionDependencies.describe("caller.sk", name,
			Set.of(signature("provider.sk", name, false, Long.class, dynamicDefault))));
		assertNull(IlFunctionDependencies.describe("caller.sk", name,
			Set.of(signature("provider.sk", name, false, Long.class, unknownModifier))));
	}

	private static Parameter<?> optionalNumber(long value) {
		return new ScriptParameter<>("value", Long.class, new SimpleLiteral<>(value, false), Modifier.OPTIONAL);
	}

	private static <T> Signature<T> signature(String provider, String name, boolean local, Class<T> returnType, Parameter<?>... parameters) {
		var named = new LinkedHashMap<String, Parameter<?>>();
		for (Parameter<?> parameter : parameters) {
			named.put(parameter.name(), parameter);
		}
		return new Signature<>(provider, name, new Parameters(named), returnType, local, null);
	}
}
