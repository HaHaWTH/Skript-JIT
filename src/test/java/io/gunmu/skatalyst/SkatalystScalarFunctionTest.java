package io.gunmu.skatalyst;

import ch.njol.skript.Skript;
import ch.njol.skript.SkriptConfig;
import ch.njol.skript.classes.ClassInfo;
import ch.njol.skript.config.Config;
import ch.njol.skript.effects.EffReturn;
import ch.njol.skript.lang.Expression;
import ch.njol.skript.lang.Trigger;
import ch.njol.skript.lang.function.FunctionEvent;
import ch.njol.skript.lang.function.FunctionRegistry;
import ch.njol.skript.lang.function.Functions;
import ch.njol.skript.lang.function.ScriptFunction;
import ch.njol.skript.lang.function.Signature;
import ch.njol.skript.lang.util.ContextlessEvent;
import ch.njol.skript.lang.util.SimpleLiteral;
import ch.njol.skript.registrations.Classes;
import ch.njol.skript.variables.Variables;
import io.gunmu.skatalyst.compiler.DirectFunction;
import io.gunmu.skatalyst.compiler.debug.ClassExporter;
import io.gunmu.skatalyst.compiler.optimize.ScalarFunctionOptimization;
import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.skriptlang.skript.common.function.FunctionParser;
import org.skriptlang.skript.common.function.FunctionReference;
import org.skriptlang.skript.common.function.FunctionReference.Argument;
import org.skriptlang.skript.common.function.FunctionReference.ArgumentType;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.BooleanSupplier;

import static org.junit.Assert.*;
import static org.objectweb.asm.Opcodes.*;

public class SkatalystScalarFunctionTest {

	private static final String MIXED_LOCALS = """
		set {_value} to {_a} + 1
		remove {_a} from {_value}
		add {_b} to {_value}
		return {_value}
		""";

	@Rule
	public final TemporaryFolder temporary = new TemporaryFolder();

	@Test
	public void numericParametersAndResultCrossTheScalarEntry() throws Exception {
		var function = parse("skatalystScalarParameters", "return {_a} * 2 + {_b}");
		Trigger trigger = body(function);
		var registry = FunctionRegistry.getRegistry();
		registry.register(null, function);
		try {
			assertEquals(21L, execute(reference(function, 8L, 5L)));
			assertTrue(Skatalyst.forceCompile(trigger));
			var direct = trigger.skatalystSite().directFunction();
			assertNotNull(describe(trigger), direct);
			assertTrue(direct.body().getClass().isHidden());
			assertEquals(21L, direct.body().invoke(8L, 5L, null, null));
			assertEquals(21.5, direct.body().invoke(8.25, 5.0, null, null));
			assertEquals(21L, execute(reference(function, 8L, 5L)));
			assertNull(direct.body().invoke(Long.MAX_VALUE, 5L, null, null));
			assertEquals((double) Long.MAX_VALUE * 2 + 5, execute(reference(function, Long.MAX_VALUE, 5L)));
			assertEquals(21.0, direct.body().invoke(8L, 5.0, null, null));
			assertEquals(21.0, execute(reference(function, 8L, 5.0)));
		} finally {
			registry.remove(function.getSignature());
			trigger.getScript().skatalystScope().close();
		}
	}

	@Test
	public void localChangesUseTheTypesOfIndividualOperations() throws Exception {
		try (Fixture fixture = install("skatalystScalarMixedLocals", MIXED_LOCALS)) {
			long precise = 1L << 53;
			assertEquals(1.5, fixture.call(precise, 0.5, false));
			assertEquals(6L, fixture.call(8L, 5L, false));
			assertEquals(6.0, fixture.call(8.25, 5L, false));
			Number overflow = fixture.call(Long.MAX_VALUE, 0.5, false);

			DirectFunction direct = fixture.compile();
			assertEquals(1.5, direct.body().invoke(precise, 0.5, null, null));
			assertEquals(1.5, fixture.call(precise, 0.5, true));
			assertEquals(6L, fixture.call(8L, 5L, true));
			assertEquals(6.0, fixture.call(8.25, 5L, true));
			assertNull(direct.body().invoke(Long.MAX_VALUE, 0.5, null, null));
			assertEquals(overflow, fixture.call(Long.MAX_VALUE, 0.5, false));

			byte[] bytecode = exportScalarClass(fixture.trigger);
			assertNativeLocalOperations(bytecode);
		}
	}

	@Test
	public void fourParameterFunctionsLinkEveryNumericArgumentShape() throws Exception {
		var function = parse("skatalystScalarFourShapes", "a: number, b: number, c: number, d: number", "number", """
			set {_value} to {_a} + {_b} * 2
			add {_c} * 4 to {_value}
			return {_value} + {_d} * 8
			""");
		Trigger trigger = body(function);
		try {
			assertTrue(Skatalyst.forceCompile(trigger));
			var direct = trigger.skatalystSite().directFunction();
			assertNotNull(describe(trigger), direct);
			var entry = direct.body();
			assertNotNull(entry);
			assertTrue(entry.getClass().isHidden());
			for (int shape = 0; shape < 16; shape++) {
				var arguments = new Number[4];
				for (int index = 0; index < arguments.length; index++) {
					long value = 2L * index + 1;
					if ((shape & (1 << index)) == 0) {
						arguments[index] = value;
					} else {
						arguments[index] = value + 0.25;
					}
				}
				Object result = entry.invoke(arguments[0], arguments[1], arguments[2], arguments[3]);
				String message = "Double argument mask " + Integer.toBinaryString(shape);
				if (shape == 0) {
					assertEquals(message, 83L, result);
				} else {
					assertEquals(message, 83.0 + 0.25 * shape, result);
				}
			}
			assertNull(entry.invoke(1L, null, 5L, 7L));
			assertNull(entry.invoke(1L, 3.0, 5L, "unsupported"));
		} finally {
			trigger.getScript().skatalystScope().close();
		}
	}

	@Test
	public void aCaseModeChangePreservesCollidingParameterBindings() throws Exception {
		boolean configured = SkriptConfig.caseInsensitiveVariables.value();
		boolean runtime = Variables.caseInsensitiveVariables;
		try {
			setCaseInsensitiveVariables(false);
			var function = parse("skatalystScalarCaseCollision", "a: number, A: number", "number", "return {_a} + 1");
			Trigger trigger = body(function);
			FunctionRegistry.getRegistry().register(null, function);
			try (Fixture fixture = new Fixture(function, trigger)) {
				assertEquals(9L, fixture.call(8L, 5L, false));
				setCaseInsensitiveVariables(true);
				assertEquals(6L, fixture.call(8L, 5L, false));
				assertTrue(Skatalyst.forceCompile(trigger));
				assertNull(trigger.skatalystSite().directFunction());
				assertEquals(6L, fixture.call(8L, 5L, false));
			}
		} finally {
			try {
				setCaseInsensitiveVariables(configured);
			} finally {
				Variables.caseInsensitiveVariables = runtime;
			}
		}
	}

	@Test
	public void conditionalReturnsAndSharedContinuationsUseTheScalarEntry() throws Exception {
		try (Fixture terminal = install("skatalystScalarIfReturn", """
				set {_value} to {_a} + 1
				if {_value} < {_b}:
					return {_value} + 2
				else:
					return {_value} - 2
				"""); Fixture continuation = install("skatalystScalarIfContinue", """
				set {_value} to {_a} + 1
				if {_value} < {_b}:
					add 2 to {_value}
				else if {_value} is {_b}:
					add 1 to {_value}
				else:
					remove 2 from {_value}
				return {_value}
				""")) {
			assertEquals(7L, terminal.call(4L, 9L, false));
			assertEquals(8.0, terminal.call(9.0, 4L, false));
			assertEquals(7L, continuation.call(4L, 9L, false));
			assertEquals(6L, continuation.call(4L, 5L, false));
			assertEquals(8.0, continuation.call(9.0, 4L, false));
			terminal.compile();
			continuation.compile();
			assertEquals(7L, terminal.call(4L, 9L, true));
			assertEquals(8.0, terminal.call(9.0, 4L, true));
			assertEquals(7L, continuation.call(4L, 9L, true));
			assertEquals(6L, continuation.call(4L, 5L, true));
			assertEquals(8.0, continuation.call(9.0, 4L, true));
		}
	}

	@Test
	public void aConditionallyUninitializedLocalRetainsTheOrdinaryFunctionPath() throws Exception {
		try (Fixture fixture = install("skatalystScalarMaybeAssigned", """
				if {_a} < {_b}:
					set {_value} to {_a} + 1
				return {_value} + 2
				""")) {
			Number initialized = fixture.call(4L, 9L, false);
			Number missing = fixture.call(9L, 4L, false);
			assertEquals(7L, initialized);
			assertEquals(2L, missing);
			assertTrue(Skatalyst.forceCompile(fixture.trigger));
			assertEquals(initialized, execute(reference(fixture.function, 4L, 9L)));
			assertEquals(missing, fixture.call(9L, 4L, false));
		}
	}

	@Test
	public void aGlobalWriteStillRunsOncePerCallThroughTheOrdinaryFunctionPath() throws Exception {
		String counter = "skatalyst-scalar-function-side-effect";
		Variables.setVariable(counter, 0L, null, false);
		try (Fixture fixture = install("skatalystScalarSideEffect", """
				set {_value} to {_a} + 1
				add 1 to {%s}
				return {_value} + {_b}
				""".formatted(counter))) {
			assertEquals(14L, fixture.call(8L, 5L, false));
			assertEquals(1L, Variables.getVariable(counter, null, false));
			assertTrue(Skatalyst.forceCompile(fixture.trigger));
			assertNull(fixture.trigger.skatalystSite().directFunction());
			assertEquals(14L, fixture.call(8L, 5L, false));
			assertEquals(2L, Variables.getVariable(counter, null, false));
		} finally {
			Variables.setVariable(counter, null, null, false);
		}
	}

	@Test
	public void throwingAwayTheScalarEntryPreservesCallerAndAssignmentCloning() throws Exception {
		try (Fixture fixture = install("skatalystScalarAssignmentClone", """
				set {_value} to {_a} + 1
				return {_value} + {_b}
				""")) {
			var nativeBody = fixture.compile().body();
			assertNotNull(nativeBody);
			assertEquals(14L, fixture.call(8L, 5L, true));
			var info = Classes.getExactClassInfo(Long.class);
			assertNotNull(info);
			var previous = info.getCloner();
			assertNull(previous);
			var field = ClassInfo.class.getDeclaredField("cloner");
			field.setAccessible(true);
			List<Long> cloned = new ArrayList<>();
			try {
				info.cloner(value -> {
					cloned.add(value);
					return value + 1;
				});
				assertNull(nativeBody.invoke(9L, 6L, null, null));
				assertTrue(cloned.isEmpty());
				assertEquals(17L, fixture.call(8L, 5L, false));
				assertEquals(List.of(8L, 5L, 10L), cloned);
			} finally {
				field.set(info, previous);
			}
		}
	}

	@Test
	public void warmPositionalArgumentsAreEvaluatedAndClonedOnceOnSuccessAndFallback() throws Exception {
		try (Fixture fixture = install("skatalystScalarPositional", "return {_a} * 2 - {_a} * 2 + {_b}")) {
			fixture.compile();
			var trace = new ArrayList<String>();
			var events = new ArrayList<FunctionEvent<?>>();
			var first = new ObservedArgument(8L, "a", trace);
			var second = new ObservedArgument(5L, "b", trace);
			var reference = reference(fixture.function, first, second);
			var layout = FunctionReference.class.getDeclaredField("cachedPositionalArguments");
			layout.setAccessible(true);

			ClassInfo<Long> info = Classes.getExactClassInfo(Long.class);
			assertNotNull(info);
			var previousCloner = info.getCloner();
			assertNull(previousCloner);
			var cloner = ClassInfo.class.getDeclaredField("cloner");
			cloner.setAccessible(true);
			boolean previousEvents = Functions.callFunctionEvents;
			var ordinaryReturn = fixture.ordinaryReturn();
			Listener listener = new Listener() {};
			try {
				Bukkit.getPluginManager().registerEvent(FunctionEvent.class, listener, EventPriority.MONITOR, (ignored, event) -> {
					if (event instanceof FunctionEvent<?> call && call.getFunction() == fixture.function) {
						events.add(call);
						trace.add(ordinaryReturn.getAsBoolean() ? "event after return" : "event");
					}
				}, Skript.getInstance());
				Functions.callFunctionEvents = true;
				info.cloner(value -> {
					trace.add("clone " + value);
					return value == Long.MAX_VALUE ? value : value + 1;
				});

				assertEquals(6L, fixture.call(reference, true));
				assertNull(layout.get(reference));
				assertEquals(List.of("a generic", "clone 8", "b generic", "clone 5", "event"), trace);

				trace.clear();
				assertEquals(6L, fixture.call(reference, true));
				var cached = layout.get(reference);
				assertNotNull(cached);
				assertEquals(List.of("a positional", "clone 8", "b positional", "clone 5", "event"), trace);

				trace.clear();
				first.value = Long.MAX_VALUE;
				assertEquals(6.0, fixture.call(reference, false));
				assertSame(cached, layout.get(reference));
				assertEquals(List.of("a positional", "clone " + Long.MAX_VALUE, "b positional", "clone 5", "event"), trace);
				assertEquals(3, events.size());
				assertEquals(3, new HashSet<>(events).size());
			} finally {
				Functions.callFunctionEvents = previousEvents;
				HandlerList.unregisterAll(listener);
				cloner.set(info, previousCloner);
			}
		}
	}

	@Test
	public void aSingleReturnConversionStillAppliesToTheDirectResult() throws Exception {
		try (Fixture fixture = install("skatalystScalarConvertedReturn", "integer", """
				set {_value} to {_a} + {_b}
				return {_value} / 2
				""")) {
			assertEquals(6L, fixture.call(8L, 5L, false));
			fixture.compile();
			assertEquals(6L, fixture.call(8L, 5L, true));
		}
	}

	@Test
	public void reloadingAFunctionDropsItsOldScalarEntry() throws Exception {
		String name = "skatalystScalarReload";
		var first = parse(name, "return {_a} + {_b}");
		var second = parse(name, "return {_a} * {_b}");
		Trigger original = body(first);
		Trigger replacement = body(second);
		var registry = FunctionRegistry.getRegistry();
		registry.register(null, first);
		try {
			var reference = reference(first, 8L, 5L);
			assertEquals(13L, execute(reference));
			assertTrue(Skatalyst.forceCompile(original));
			assertNotNull(describe(original), original.skatalystSite().directFunction());
			assertEquals(13L, execute(reference));

			original.getScript().skatalystScope().close();
			registry.remove(first.getSignature());
			first.getSignature().calls().forEach(FunctionReference::invalidate);
			assertNull(original.skatalystSite().directFunction());

			registry.register(null, second);
			assertEquals(40L, execute(reference));
			assertTrue(Skatalyst.forceCompile(replacement));
			assertNotNull(describe(replacement), replacement.skatalystSite().directFunction());
			assertEquals(40L, execute(reference));
		} finally {
			registry.remove(first.getSignature());
			registry.remove(second.getSignature());
			original.getScript().skatalystScope().close();
			replacement.getScript().skatalystScope().close();
		}
	}

	private static String describe(Trigger trigger) {
		var statement = trigger.skatalystItems().getFirst();
		var expression = statement instanceof EffReturn result ? result.skatalystScalarValue() : null;
		return "signature=" + trigger.skatalystSite().functionSignature() + ", next=" + trigger.getActualNext()
			+ ", external=" + statement.skatalystExposesLocals() + ", return="
			+ (expression == null ? "none" : expression.getClass().getName() + " / " + expression.getReturnType())
			+ ", compiled=" + Skatalyst.compiledCode(trigger).directFunction();
	}

	private static void setCaseInsensitiveVariables(boolean enabled) throws IOException {
		byte[] setting = ("case-insensitive variables: " + enabled + "\n").getBytes(StandardCharsets.UTF_8);
		Config config = new Config(new ByteArrayInputStream(setting), "scalar-case-test.sk", false, false, ":");
		SkriptConfig.caseInsensitiveVariables.set(config, "");
	}

	private static ScriptFunction<Number> parse(String name, String source) throws IOException {
		return parse(name, "number", source);
	}

	private static ScriptFunction<Number> parse(String name, String resultType, String source) throws IOException {
		return parse(name, "a: number, b: number", resultType, source);
	}

	private static ScriptFunction<Number> parse(String name, String parameters, String resultType, String source) throws IOException {
		return SkatalystExecutionTest.parseBody(source, node -> {
			@SuppressWarnings("unchecked")
			Signature<Number> signature = (Signature<Number>) FunctionParser.parse(
				"skatalyst-test.sk", name, parameters, resultType, false);
			assertNotNull(signature);
			return new ScriptFunction<>(signature, node);
		});
	}

	private static Trigger body(ScriptFunction<?> function) throws ReflectiveOperationException {
		var field = ScriptFunction.class.getDeclaredField("trigger");
		field.setAccessible(true);
		Trigger trigger = (Trigger) field.get(function);
		trigger.getScript().skatalystScope().activate();
		return trigger;
	}

	private static FunctionReference<Number> reference(ScriptFunction<Number> function, Number first, Number second) {
		return reference(function, new SimpleLiteral<>(first, false), new SimpleLiteral<>(second, false));
	}

	@SuppressWarnings("unchecked")
	private static FunctionReference<Number> reference(ScriptFunction<Number> function, Expression<?> first, Expression<?> second) {
		Argument<Expression<?>>[] arguments = (Argument<Expression<?>>[]) new Argument<?>[]{
			new Argument<>(ArgumentType.UNNAMED, null, first),
			new Argument<>(ArgumentType.UNNAMED, null, second)
		};
		return new FunctionReference<>(null, function.getSignature().getName(), function.getSignature(), arguments);
	}

	private static Number execute(FunctionReference<Number> reference) {
		Number result = reference.execute(ContextlessEvent.get());
		reference.function().resetReturnValue();
		return result;
	}

	private static Fixture install(String name, String source) throws Exception {
		return install(name, "number", source);
	}

	private static Fixture install(String name, String resultType, String source) throws Exception {
		ScriptFunction<Number> function = parse(name, resultType, source);
		Trigger trigger = body(function);
		FunctionRegistry.getRegistry().register(null, function);
		return new Fixture(function, trigger);
	}

	private record Fixture(ScriptFunction<Number> function, Trigger trigger) implements AutoCloseable {
		private DirectFunction compile() {
			assertTrue(Skatalyst.forceCompile(trigger));
			var direct = trigger.skatalystSite().directFunction();
			assertNotNull(describe(trigger), direct);
			return direct;
		}

		private Number call(Number a, Number b, boolean expectedDirect) throws ReflectiveOperationException {
			return call(reference(function, a, b), expectedDirect);
		}

		private BooleanSupplier ordinaryReturn() throws ReflectiveOperationException {
			var field = ScriptFunction.class.getDeclaredField("returnState");
			field.setAccessible(true);
			var state = (ThreadLocal<?>) field.get(function);
			var returned = state.get().getClass().getDeclaredField("set");
			returned.setAccessible(true);
			return () -> {
				try {
					return returned.getBoolean(state.get());
				} catch (IllegalAccessException exception) {
					throw new AssertionError(exception);
				}
			};
		}

		private Number call(FunctionReference<Number> reference, boolean expectedDirect) throws ReflectiveOperationException {
			var returned = ordinaryReturn();
			try {
				Number result = reference.execute(ContextlessEvent.get());
				// Only the ordinary path invokes EffReturn and stores results on the ScriptFunction.
				assertEquals("unexpected function execution path", !expectedDirect, returned.getAsBoolean());
				return result;
			} finally {
				function.resetReturnValue();
			}
		}

		@Override
		public void close() {
			FunctionRegistry.getRegistry().remove(function.getSignature());
			trigger.getScript().skatalystScope().close();
		}
	}

	private static final class ObservedArgument extends SimpleLiteral<Number> {
		private static final StackWalker STACK = StackWalker.getInstance();
		private final String name;
		private final List<String> trace;
		private long value;

		private ObservedArgument(long value, String name, List<String> trace) {
			super(new Number[] {value}, Number.class, false);
			this.value = value;
			this.name = name;
			this.trace = trace;
		}

		@Override
		public Number getSingle(Event event) {
			boolean positional = STACK.walk(frames -> frames.anyMatch(frame -> frame.getClassName()
				.equals("org.skriptlang.skript.common.function.PositionalFunctionArguments$Layout")));
			trace.add(name + (positional ? " positional" : " generic"));
			return value;
		}
	}

	private byte[] exportScalarClass(Trigger trigger) throws Exception {
		Path root = temporary.getRoot().toPath().resolve("classes");
		var constructor = ClassExporter.class.getDeclaredConstructor(Path.class, boolean.class);
		constructor.setAccessible(true);
		ClassExporter exporter = constructor.newInstance(root, true);
		var open = ClassExporter.class.getDeclaredMethod("open", Trigger.class, long.class);
		open.setAccessible(true);
		var generation = ClassExporter.class.getDeclaredMethod("currentGeneration");
		generation.setAccessible(true);
		var compilation = (ClassExporter.Compilation) open.invoke(exporter, trigger, generation.invoke(exporter));
		assertNotNull(compilation);
		assertNotNull(ScalarFunctionOptimization.compile(trigger, compilation));
		try (var files = Files.list(root)) {
			Path directory = files.findFirst().orElseThrow();
			return Files.readAllBytes(directory.resolve("scalar-function.class"));
		}
	}

	private static void assertNativeLocalOperations(byte[] bytecode) {
		Set<Integer> instructions = new HashSet<>();
		List<String> frameAccess = new ArrayList<>();
		new ClassReader(bytecode).accept(new ClassVisitor(ASM5) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
				if (!name.equals("invoke")) return null;
				return new MethodVisitor(ASM5) {
					@Override
					public void visitInsn(int opcode) {
						instructions.add(opcode);
					}

					@Override
					public void visitTypeInsn(int opcode, String type) {
						if (opcode == NEW && type.equals("ch/njol/skript/lang/function/FunctionEvent")) frameAccess.add(type);
					}

					@Override
					public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
						if (owner.equals("ch/njol/skript/variables/Variables")) frameAccess.add(name);
					}

					@Override
					public void visitLdcInsn(Object value) {
						// Method and constructor calls suffice here, including when the class uses condy.
					}
				};
			}
		}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		assertTrue(instructions.toString(), instructions.containsAll(Set.of(LADD, LSUB, DADD, DSUB)));
		assertTrue(frameAccess.toString(), frameAccess.isEmpty());
	}
}
