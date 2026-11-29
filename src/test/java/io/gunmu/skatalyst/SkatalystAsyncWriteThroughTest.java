package io.gunmu.skatalyst;

import ch.njol.skript.ScriptLoader;
import ch.njol.skript.Skript;
import ch.njol.skript.SkriptEventHandler;
import ch.njol.skript.classes.ClassInfo;
import ch.njol.skript.effects.EffChange;
import ch.njol.skript.lang.SkriptEvent.ListeningBehavior;
import ch.njol.skript.lang.Trigger;
import ch.njol.skript.lang.TriggerItem;
import ch.njol.skript.lang.parser.ParserInstance;
import ch.njol.skript.lang.util.SimpleEvent;
import ch.njol.skript.registrations.Classes;
import ch.njol.skript.test.runner.SkriptAsyncJUnitTest;
import ch.njol.skript.variables.Variables;
import io.gunmu.skatalyst.compiler.BytecodeCompiler;
import io.gunmu.skatalyst.compiler.optimize.CoreOptimizations;
import org.bukkit.Bukkit;
import org.bukkit.event.Event;
import org.bukkit.event.EventPriority;
import org.bukkit.event.HandlerList;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.junit.Test;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

import static org.junit.Assert.*;
import static org.objectweb.asm.Opcodes.*;

public class SkatalystAsyncWriteThroughTest extends SkriptAsyncJUnitTest {

	private static final String THREE_WRITES = """
		set {_x} to {_x} * 2 + 1
		add {_delta} to {_x}
		remove 2 from {_x}
		""";

	@Test
	public void escapedBranchEmitsPrimitiveArithmeticBeforeAnImmediateWrite() throws Exception {
		onServerThread(() -> {
			for (var statement : List.of(new Arithmetic(THREE_WRITES, LMUL, DMUL, true),
					new Arithmetic("add {_delta} to {_x}", LADD, DADD, false),
					new Arithmetic("remove {_delta} from {_x}", LSUB, DSUB, false))) {
				Trigger trigger = parse(statement.source);
				TriggerItem first = trigger.skatalystItems().getFirst();
				var plan = CoreOptimizations.plan(trigger).get(first);
				assertNotNull(statement.source, plan);
				var methods = readGeneratedMethods(trigger, Map.of(first, plan));
				var walk = methods.remove("walk");
				assertNotNull(walk);
				assertEquals(statement.source, 1, methods.size());
				var helper = methods.entrySet().iterator().next();
				if (statement.batched) assertTrue(statement.source, walk.hasEscapeBranch());
				assertTrue(statement.source, walk.callsWriteThrough(helper.getKey()));
				assertTrue(statement.source, helper.getValue().writesAfterArithmetic(statement.integral));
				assertTrue(statement.source, helper.getValue().writesAfterArithmetic(statement.decimal));
			}
			return null;
		});
	}

	private static Map<String, WriteThroughInstructions> readGeneratedMethods(Trigger trigger,
			Map<TriggerItem, BytecodeCompiler.Optimization> plans) throws ReflectiveOperationException {
		var bytecode = new ClassReader(SkatalystExecutionTest.generatedChunkBytes(trigger, plans, Integer.MAX_VALUE));
		Map<String, WriteThroughInstructions> methods = new HashMap<>();
		bytecode.accept(new ClassVisitor(ASM5) {
			@Override
			public MethodVisitor visitMethod(int access, String name, String descriptor, String signature, String[] exceptions) {
				if (!name.equals("walk") && !name.startsWith("writeThrough$")) return null;
				var method = new WriteThroughInstructions(bytecode.getClassName());
				methods.put(name, method);
				return method;
			}
		}, ClassReader.SKIP_DEBUG | ClassReader.SKIP_FRAMES);
		return methods;
	}

	@Test
	public void asyncDispatchPublishesEveryWriteAndPrimaryDispatchStillBatches() throws Exception {
		Trigger trigger = register(THREE_WRITES);
		try {
			ProbeEvent baseline = dispatch(true, 4L, 3L);
			assertEquals(10L, baseline.result);
			assertEquals(List.of(4L, 9L, 12L), baseline.beforeWrites());
			assertEquals(List.of(false, false, false), baseline.generatedWrites());
			compile(trigger);

			ProbeEvent async = dispatch(true, 4L, 3L);
			assertTrue(Skatalyst.localsEscaped(async));
			assertEquals(baseline.result, async.result);
			assertEquals(baseline.beforeWrites(), async.beforeWrites());
			assertEquals(List.of(true, true, true), async.generatedWrites());

			ProbeEvent primary = onServerThread(() -> dispatch(false, 4L, 3L));
			assertFalse(Skatalyst.localsEscaped(primary));
			assertEquals(baseline.result, primary.result);
			assertEquals(List.of(4L), primary.beforeWrites());
			assertEquals(List.of(true), primary.generatedWrites());
		} finally {
			unregister(trigger);
		}
	}

	@Test
	public void asyncLoopFallbackReachesWriteThroughOnEveryIteration() throws Exception {
		Trigger trigger = register("""
			while {_x} < 7:
			\tadd 1 to {_x}
			loop 3 times:
			\tadd 2 to {_x}
			""");
		try {
			ProbeEvent baseline = dispatch(true, 4L, null);
			assertEquals(13L, baseline.result);
			assertEquals(List.of(4L, 5L, 6L, 7L, 9L, 11L), baseline.beforeWrites());
			compile(trigger);
			var code = Skatalyst.compiledCode(trigger);
			assertNotNull(code);
			assertTrue(code.optimized(trigger.skatalystItems().get(1)));

			ProbeEvent compiled = dispatch(true, 4L, null);
			assertTrue(Skatalyst.localsEscaped(compiled));
			assertEquals(baseline.result, compiled.result);
			assertEquals(baseline.beforeWrites(), compiled.beforeWrites());
			assertEquals(List.of(true, true, true, true, true, true), compiled.generatedWrites());
		} finally {
			unregister(trigger);
		}
	}

	@Test
	public void decimalAndMixedChangesAgreeWithTheInterpreter() throws Exception {
		Trigger trigger = register(THREE_WRITES);
		try {
			ProbeEvent mixed = dispatch(true, 4.25, 3L);
			ProbeEvent integer = dispatch(true, 4.25, 3);
			ProbeEvent decimal = dispatch(true, 4.25, 3.5);
			assertEquals(10.5, mixed.result);
			assertEquals(10.5, integer.result);
			assertEquals(11.0, decimal.result);
			compile(trigger);
			for (ProbeEvent baseline : List.of(mixed, integer, decimal)) {
				ProbeEvent compiled = dispatch(true, baseline.initial, baseline.delta);
				assertEquals(baseline.result, compiled.result);
				assertEquals(baseline.beforeWrites(), compiled.beforeWrites());
				assertEquals(List.of(true, true, true), compiled.generatedWrites());
			}
		} finally {
			unregister(trigger);
		}
	}

	@Test
	public void decimalArithmeticPreservesSignedZeroAndNan() throws Exception {
		assertEscapedDecimal("set {_x} to {_delta} * 1.0", 4.0, -0.0, -0.0);
		assertEscapedDecimal("set {_x} to {_delta} / {_x}", 0.0, 0.0, Double.NaN);
	}

	private static void assertEscapedDecimal(String source, double initial, double delta, double expected) throws Exception {
		Trigger trigger = register(source);
		try {
			ProbeEvent baseline = dispatch(true, initial, delta);
			assertEquals(expected, baseline.result);
			compile(trigger);
			ProbeEvent compiled = dispatch(true, initial, delta);
			assertEquals(baseline.result, compiled.result);
			assertEquals(List.of(true), compiled.generatedWrites());
		} finally {
			unregister(trigger);
		}
	}

	@Test
	public void repeatedReadInTheSameExpressionObservesTheCurrentValue() throws Exception {
		Trigger trigger = register("set {_x} to {_x} + {_x}");
		try {
			ProbeEvent baseline = dispatch(true, 4L, null, true);
			assertEquals(14L, baseline.result);
			assertEquals(List.of(10L), baseline.beforeWrites());
			compile(trigger);
			ProbeEvent compiled = dispatch(true, 4L, null, true);
			assertEquals(baseline.result, compiled.result);
			assertEquals(baseline.beforeWrites(), compiled.beforeWrites());
			assertEquals(List.of(true), compiled.generatedWrites());
		} finally {
			unregister(trigger);
		}
	}

	@Test
	public void addReadsItsTargetAfterTheRhsClonerHasRun() throws Exception {
		ClassInfo<Long> info = Classes.getExactClassInfo(Long.class);
		assertNotNull(info);
		var original = info.getCloner();
		assertNull(original);
		var field = ClassInfo.class.getDeclaredField("cloner");
		field.setAccessible(true);
		List<Long> inputs = new ArrayList<>();
		var current = new AtomicReference<ProbeEvent>();
		Thread caller = Thread.currentThread();
		Trigger trigger = register("add {_delta} to {_x}");
		try {
			onServerThread(() -> {
				info.cloner(value -> {
					if (Thread.currentThread() != caller) return value;
					inputs.add(value);
					Variables.setVariable("x", 10L, current.get(), true);
					return value + 1;
				});
				return null;
			});
			ProbeEvent baseline = new ProbeEvent(true, 4L, 2L, false);
			current.set(baseline);
			dispatch(baseline);
			assertEquals(13L, baseline.result);
			assertEquals(List.of(4L, 10L), baseline.beforeWrites());
			compile(trigger);

			ProbeEvent compiled = new ProbeEvent(true, 4L, 2L, false);
			current.set(compiled);
			dispatch(compiled);
			assertEquals(baseline.result, compiled.result);
			assertEquals(baseline.beforeWrites(), compiled.beforeWrites());
			assertEquals(List.of(2L, 2L), inputs);
		} finally {
			onServerThread(() -> {
				try {
					field.set(info, original);
				} finally {
					unregisterOnServerThread(trigger);
				}
				return null;
			});
		}
	}

	@Test
	public void overflowAndMissingInputsRetainOriginalChangeSemantics() throws Exception {
		for (Case test : List.of(
			new Case("set {_x} to {_delta} + 1", 4L, Long.MAX_VALUE),
			new Case("add {_delta} to {_x}", Long.MAX_VALUE, 1L),
			new Case("remove {_delta} from {_x}", Long.MIN_VALUE, 1L),
			new Case("set {_x} to {_delta} + 1", 4L, null),
			new Case("add {_delta} to {_x}", null, 1L),
			new Case("remove {_delta} from {_x}", 4L, null))) {
			Trigger trigger = register(test.source);
			try {
				ProbeEvent baseline = dispatch(true, test.initial, test.delta);
				compile(trigger);
				ProbeEvent compiled = dispatch(true, test.initial, test.delta);
				assertEquals(test.toString(), baseline.result, compiled.result);
				assertEquals(test.toString(), baseline.beforeWrites(), compiled.beforeWrites());
			} finally {
				unregister(trigger);
			}
		}
	}

	private record Case(String source, @Nullable Number initial, @Nullable Number delta) {}
	private record Arithmetic(String source, int integral, int decimal, boolean batched) {}

	private static final class WriteThroughInstructions extends MethodVisitor {
		private static final String VARIABLES = "ch/njol/skript/variables/Variables";
		private final String generatedClass;
		private final List<Step> instructions = new ArrayList<>();
		private final Map<Label, Integer> labels = new IdentityHashMap<>();
		private @Nullable Label escapeTarget;
		private int escapeFallthrough = -1;
		private @Nullable Boolean jumpWhenEscaped;

		private WriteThroughInstructions(String generatedClass) {
			super(ASM5);
			this.generatedClass = generatedClass;
		}

		@Override
		public void visitLdcInsn(Object value) {
			// This visitor tracks control flow and operations, irrespective of the constant format.
		}

		@Override
		public void visitLabel(Label label) {
			labels.put(label, instructions.size());
		}

		@Override
		public void visitMethodInsn(int opcode, String owner, String name, String descriptor, boolean isInterface) {
			if (owner.equals(VARIABLES) && name.equals("setVariable")) {
				instructions.add(new Step(opcode, List.of(), true, null));
			} else if (owner.equals(VARIABLES) && name.equals("skatalystCanBatchScalarWrites")) {
				jumpWhenEscaped = false;
			} else if (owner.equals("io/gunmu/skatalyst/Skatalyst") && name.equals("localsEscaped")) {
				jumpWhenEscaped = true;
			} else if (opcode == INVOKESTATIC && owner.equals(generatedClass) && name.startsWith("writeThrough$")) {
				assertEquals("(Lorg/bukkit/event/Event;)Lch/njol/skript/lang/TriggerItem;", descriptor);
				instructions.add(new Step(opcode, List.of(), false, name));
			}
		}

		@Override
		public void visitJumpInsn(int opcode, Label label) {
			instructions.add(new Step(opcode, List.of(label), false, null));
			if (jumpWhenEscaped != null && escapeTarget == null && escapeFallthrough == -1) {
				assertTrue(opcode == IFEQ || opcode == IFNE);
				if ((opcode == IFNE) == jumpWhenEscaped) {
					escapeTarget = label;
				} else {
					escapeFallthrough = instructions.size();
				}
			}
			jumpWhenEscaped = null;
		}

		@Override
		public void visitTableSwitchInsn(int min, int max, Label dflt, Label... cases) {
			var targets = new ArrayList<>(List.of(cases));
			targets.add(dflt);
			instructions.add(new Step(TABLESWITCH, targets, false, null));
		}

		@Override
		public void visitInsn(int opcode) {
			instructions.add(new Step(opcode, List.of(), false, null));
		}

		private boolean hasEscapeBranch() {
			return escapeTarget != null || escapeFallthrough != -1;
		}

		private boolean callsWriteThrough(String helper) {
			int entry = escapeTarget != null ? labels.get(escapeTarget) : Math.max(0, escapeFallthrough);
			return reaches(entry, -1, step -> helper.equals(step.helper));
		}

		private boolean writesAfterArithmetic(int opcode) {
			return reaches(0, opcode, Step::write);
		}

		private boolean reaches(int entry, int opcode, Predicate<Step> destination) {
			Set<Path> visited = new HashSet<>();
			var pending = new ArrayDeque<Path>();
			pending.add(new Path(entry, opcode == -1));
			while (!pending.isEmpty()) {
				Path path = pending.removeLast();
				if (path.index == instructions.size() || !visited.add(path)) continue;
				Step step = instructions.get(path.index);
				if (path.arithmetic && destination.test(step)) return true;
				if (step.opcode == ARETURN || step.opcode == RETURN || step.opcode == ATHROW) continue;
				boolean arithmetic = path.arithmetic || step.opcode == opcode;
				for (Label target : step.targets) {
					pending.add(new Path(labels.get(target), arithmetic));
				}
				if (step.opcode != GOTO && step.opcode != TABLESWITCH) {
					pending.add(new Path(path.index + 1, arithmetic));
				}
			}
			return false;
		}

		private record Step(int opcode, List<Label> targets, boolean write, @Nullable String helper) {}
		private record Path(int index, boolean arithmetic) {}
	}

	private static Trigger register(String source) throws Exception {
		return onServerThread(() -> {
			Trigger trigger = parse(source);
			SkriptEventHandler.registerBukkitEvent(trigger, ProbeEvent.class);
			return trigger;
		});
	}

	private static Trigger parse(String source) throws IOException {
		return SkatalystExecutionTest.parseBody(source, node -> {
			List<TriggerItem> items = new ArrayList<>(ScriptLoader.loadItems(node));
			TriggerItem observer = new TriggerItem() {
				@Override
				protected boolean run(Event event) {
					ProbeEvent probe = (ProbeEvent) event;
					probe.result = Variables.getVariable("x", event, true);
					probe.ranOnPrimary = Bukkit.isPrimaryThread();
					probe.completed = true;
					return true;
				}

				@Override
				public String toString(@Nullable Event event, boolean debug) {
					return "record final local";
				}
			};
			items.getLast().setNext(observer);
			items.add(observer);
			SimpleEvent async = new SimpleEvent() {
				@Override
				public boolean canExecuteAsynchronously() {
					return true;
				}

				@Override
				public EventPriority getEventPriority() {
					return EventPriority.NORMAL;
				}

				@Override
				public ListeningBehavior getListeningBehavior() {
					return ListeningBehavior.ANY;
				}
			};
			return new Trigger(ParserInstance.get().getCurrentScript(), "Async write-through", async, items);
		});
	}

	private static void compile(Trigger trigger) throws Exception {
		onServerThread(() -> {
			assertTrue(Skatalyst.forceCompile(trigger));
			var code = Skatalyst.compiledCode(trigger);
			assertNotNull(code);
			assertTrue(code.optimized(trigger.skatalystItems().getFirst()));
			return null;
		});
	}

	private static void unregister(Trigger trigger) throws Exception {
		onServerThread(() -> {
			unregisterOnServerThread(trigger);
			return null;
		});
	}

	private static void unregisterOnServerThread(Trigger trigger) {
		SkriptEventHandler.unregisterBukkitEvents(trigger);
		Skatalyst.invalidate(trigger);
	}

	private static ProbeEvent dispatch(boolean async, @Nullable Number initial, @Nullable Number delta) {
		return dispatch(async, initial, delta, false);
	}

	private static ProbeEvent dispatch(boolean async, @Nullable Number initial, @Nullable Number delta, boolean replaceSecondRead) {
		return dispatch(new ProbeEvent(async, initial, delta, replaceSecondRead));
	}

	private static ProbeEvent dispatch(ProbeEvent event) {
		boolean async = event.isAsynchronous();
		assertEquals(!async, Bukkit.isPrimaryThread());
		try {
			if (event.initial != null) Variables.setVariable("x", event.initial, event, true);
			if (event.delta != null) Variables.setVariable("delta", event.delta, event, true);
			event.track = true;
			Bukkit.getPluginManager().callEvent(event);
			assertTrue("the last trigger item must run", event.completed);
			assertEquals(!async, event.ranOnPrimary);
			assertNull(Variables.copyLocalVariables(event));
			return event;
		} finally {
			event.track = false;
			Variables.removeLocals(event);
		}
	}

	private static <T> T onServerThread(Callable<T> action) throws Exception {
		return Bukkit.getScheduler().callSyncMethod(Skript.getInstance(), action).get(15, TimeUnit.SECONDS);
	}

	private record Write(@Nullable Object before, boolean generated) {}

	public static final class ProbeEvent extends Event {
		private static final HandlerList HANDLERS = new HandlerList();
		private static final StackWalker WALKER = StackWalker.getInstance(Set.of(
			StackWalker.Option.RETAIN_CLASS_REFERENCE, StackWalker.Option.SHOW_HIDDEN_FRAMES));
		private final @Nullable Number initial, delta;
		private final boolean replaceSecondRead;
		private final List<Write> writes = new ArrayList<>();
		private int reads;
		private boolean track, inspecting, ranOnPrimary, completed;
		private @Nullable Object result;

		private ProbeEvent(boolean async, @Nullable Number initial, @Nullable Number delta, boolean replaceSecondRead) {
			super(async);
			this.initial = initial;
			this.delta = delta;
			this.replaceSecondRead = replaceSecondRead;
		}

		private List<Object> beforeWrites() {
			return writes.stream().map(Write::before).toList();
		}

		private List<Boolean> generatedWrites() {
			return writes.stream().map(Write::generated).toList();
		}

		@Override
		public int hashCode() {
			if (track && !inspecting) {
				inspecting = true;
				try {
					var frames = WALKER.walk(stream -> stream.toList());
					if (frames.stream().anyMatch(frame -> frame.getDeclaringClass() == Variables.class
							&& frame.getMethodName().equals("setVariable"))) {
						boolean original = frames.stream().anyMatch(frame -> frame.getDeclaringClass() == EffChange.class
							&& frame.getMethodName().equals("execute"));
						boolean generated = frames.stream().anyMatch(frame -> frame.getDeclaringClass().isHidden()
							&& frame.getClassName().startsWith("io.gunmu.skatalyst.compiler.CompiledTrigger"));
						writes.add(new Write(Variables.getVariable("x", this, true), generated && !original));
					} else if (replaceSecondRead && frames.stream().anyMatch(frame -> frame.getDeclaringClass() == Variables.class
							&& frame.getMethodName().equals("getVariable")) && ++reads == 2) {
						Variables.setVariable("x", 10L, this, true);
					}
				} finally {
					inspecting = false;
				}
			}
			return super.hashCode();
		}

		public static HandlerList getHandlerList() {
			return HANDLERS;
		}

		@Override
		public @NotNull HandlerList getHandlers() {
			return HANDLERS;
		}
	}

}
