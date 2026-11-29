package io.gunmu.skatalyst.compiler;

import ch.njol.skript.lang.LoopSection;
import ch.njol.skript.lang.Trigger;
import ch.njol.skript.lang.TriggerItem;
import ch.njol.skript.lang.TriggerSection;
import io.gunmu.skatalyst.Skatalyst;
import io.gunmu.skatalyst.compiler.control.BranchOptimizations;
import io.gunmu.skatalyst.compiler.debug.ClassExporter;
import io.gunmu.skatalyst.compiler.optimize.CoreOptimizations;
import io.gunmu.skatalyst.compiler.optimize.ScalarFunctionOptimization;
import org.bukkit.event.Event;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.ClassWriter;
import org.objectweb.asm.ConstantDynamic;
import org.objectweb.asm.Handle;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.objectweb.asm.Opcodes.*;

@ApiStatus.Internal
public final class BytecodeCompiler {

	private static final int CHUNK_ITEMS = 32;
	private static final int MAX_CODE_BYTES = 6_000;
	private static final int ENTRY = 1;
	private static final int EVENT = 2;
	private static final int CURRENT = 3;
	private static final int NEXT = 4;
	private static final String HIDDEN_NAME = "io/gunmu/skatalyst/compiler/CompiledTrigger";
	private static final String HIDDEN_FUNCTION = "io/gunmu/skatalyst/compiler/CompiledScalarFunction";
	private static final String OBJECT = Type.getDescriptor(Object.class);
	private static final String INVOKE_FUNCTION = "(" + OBJECT.repeat(DirectFunction.MAX_PARAMETERS) + ")" + OBJECT;
	private static final String HANDLE = Type.getInternalName(MethodHandle.class);
	private static final Type TRIGGER_ITEM = Type.getType(TriggerItem.class);
	private static final Type EVENT_TYPE = Type.getType(Event.class);
	private static final String WALK = Type.getMethodDescriptor(TRIGGER_ITEM, TRIGGER_ITEM, EVENT_TYPE);
	private static final String WALK_CHUNK = Type.getMethodDescriptor(TRIGGER_ITEM, Type.INT_TYPE, EVENT_TYPE);
	private static final String WRITE_THROUGH = Type.getMethodDescriptor(TRIGGER_ITEM, EVENT_TYPE);
	private static final String WALK_FAILURE = Type.getInternalName(CompiledCode.WalkFailure.class);
	private static final Handle CLASS_DATA = new Handle(H_INVOKESTATIC, Type.getInternalName(MethodHandles.class),
		"classDataAt", Type.getMethodDescriptor(Type.getType(Object.class), Type.getType(MethodHandles.Lookup.class),
		Type.getType(String.class), Type.getType(Class.class), Type.INT_TYPE), false);

	private BytecodeCompiler() {
	}

	public static CompiledCode compile(Trigger trigger) {
		return compile(trigger, ClassExporter.generation());
	}

	public static CompiledCode compile(Trigger trigger, long exportGeneration) {
		ClassExporter.Compilation export = ClassExporter.begin(trigger, exportGeneration);
		Map<TriggerItem, Optimization> optimizations = BranchOptimizations.plan(trigger);
		optimizations.putAll(CoreOptimizations.plan(trigger));
		CompiledCode code = compile(trigger, optimizations, export);
		DirectFunction function = ScalarFunctionOptimization.compile(trigger, export);
		return function == null ? code : code.withFunction(function);
	}

	public static DirectFunction compileFunction(List<String> parameters, DirectFunction.@Nullable ReturnConversion conversion, Consumer<Emitter> emit) {
		return compileFunction(parameters, conversion, emit, null);
	}

	public static DirectFunction compileFunction(List<String> parameters, DirectFunction.@Nullable ReturnConversion conversion,
												 Consumer<Emitter> emit, ClassExporter.@Nullable Compilation export) {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		writer.visit(V21, ACC_FINAL | ACC_SUPER, HIDDEN_FUNCTION, null,
			"java/lang/Object", new String[]{Type.getInternalName(DirectFunction.Body.class)});
		writeConstructor(writer);
		MethodVisitor method = writer.visitMethod(ACC_PUBLIC, "invoke", INVOKE_FUNCTION, null, null);
		Emitter emitter = new Emitter(new ClassBindings(writer), method, TriggerItem.skatalystWalkHandle(), EVENT);
		emitter.nextLocal = DirectFunction.MAX_PARAMETERS + 1;
		method.visitCode();
		emit.accept(emitter);
		method.visitMaxs(0, 0);
		method.visitEnd();
		writer.visitEnd();
		return new DirectFunction(parameters, (DirectFunction.Body) link(writer, emitter.bindings.constants, export, true), conversion,
			List.copyOf(emitter.bindings.dependencies));
	}

	public static CompiledCode compile(Trigger trigger, Map<TriggerItem, Optimization> optimizations) {
		return compile(trigger, optimizations, ClassExporter.begin(trigger, ClassExporter.generation()));
	}

	private static CompiledCode compile(Trigger trigger, Map<TriggerItem, Optimization> optimizations,
										ClassExporter.@Nullable Compilation export) {
		List<Item> items = new ArrayList<>();
		Set<TriggerItem> visited = Collections.newSetFromMap(new IdentityHashMap<>());
		collect(trigger, null, null, null, items, visited);

		IdentityHashMap<TriggerItem, CompiledCode.Entry> entries = new IdentityHashMap<>();
		Set<TriggerItem> optimized = Collections.newSetFromMap(new IdentityHashMap<>());
		Set<BooleanSupplier> dependencies = Collections.newSetFromMap(new IdentityHashMap<>());
		if (items.size() != 1 || optimizations.containsKey(trigger)) {
			MethodHandle walkHandle = TriggerItem.skatalystWalkHandle();
			for (int start = 0; start < items.size(); start += CHUNK_ITEMS) {
				List<Item> chunkItems = items.subList(start, Math.min(start + CHUNK_ITEMS, items.size()));
				installChunk(chunkItems, walkHandle, optimizations, optimized, entries, dependencies, export);
			}
		}
		return new CompiledCode(entries, optimized, List.copyOf(dependencies), null);
	}

	private static void collect(TriggerItem node, @Nullable TriggerItem following, @Nullable TriggerItem exit,
								@Nullable TriggerItem ancestorExit, List<Item> items, Set<TriggerItem> visited) {
		if (!visited.add(node)) {
			return;
		}

		List<TriggerItem> children = node instanceof TriggerSection section ? section.skatalystItems() : List.of();
		items.add(new Item(node, children.isEmpty() ? null : children.getFirst(), following, exit, ancestorExit));
		TriggerItem childExit = node instanceof LoopSection ? node : following;
		// Branch tails can be retargeted to their enclosing section's continuation.
		TriggerItem childAncestorExit = exit != null && exit != childExit ? exit : ancestorExit;
		for (int index = 0; index < children.size(); index++) {
			TriggerItem childFollowing = index + 1 < children.size() ? children.get(index + 1) : childExit;
			collect(children.get(index), childFollowing, childExit, childAncestorExit, items, visited);
		}
	}

	private static void installChunk(List<Item> items, MethodHandle walkHandle, Map<TriggerItem, Optimization> plans,
									 Set<TriggerItem> optimized, IdentityHashMap<TriggerItem, CompiledCode.Entry> entries,
									 Set<BooleanSupplier> dependencies, ClassExporter.@Nullable Compilation export) {
		EncodedChunk encoded = encodeChunk(items, walkHandle, plans);
		if (encoded.length() > MAX_CODE_BYTES) {
			if (items.size() > 1) {
				int half = items.size() / 2;
				installChunk(items.subList(0, half), walkHandle, plans, optimized, entries, dependencies, export);
				installChunk(items.subList(half, items.size()), walkHandle, plans, optimized, entries, dependencies, export);
				return;
			}
			encoded = encodeChunk(items, walkHandle, Map.of());
		}
		CompiledCode.Chunk chunk = encoded.link(export);
		optimized.addAll(encoded.optimized());
		dependencies.addAll(encoded.dependencies());
		for (int index = 0; index < items.size(); index++) {
			entries.put(items.get(index).node(), new CompiledCode.Entry(chunk, index));
		}
	}

	private static EncodedChunk encodeChunk(List<Item> items, MethodHandle walkHandle, Map<TriggerItem, Optimization> optimizations) {
		ClassWriter writer = new ClassWriter(ClassWriter.COMPUTE_FRAMES);
		writer.visit(V21, ACC_FINAL | ACC_SUPER, HIDDEN_NAME, null, "java/lang/Object",
			new String[]{Type.getInternalName(CompiledCode.Chunk.class)});
		writeConstructor(writer);

		MethodVisitor method = writer.visitMethod(ACC_PUBLIC, "walk", WALK_CHUNK, null, null);
		Emitter emitter = new Emitter(new ClassBindings(writer), method, walkHandle, EVENT);
		Label[] labels = new Label[items.size()];
		Map<TriggerItem, Label> targets = new IdentityHashMap<>();
		for (int index = 0; index < items.size(); index++) {
			Label label = new Label();
			labels[index] = label;
			targets.put(items.get(index).node(), label);
		}

		Label body = new Label();
		Label end = new Label();
		Label handler = new Label();
		Label invalid = new Label();
		List<TriggerItem> optimized = new ArrayList<>();
		List<ColdExit> coldExits = new ArrayList<>();
		method.visitCode();
		// skripts only need Exceptions
		method.visitTryCatchBlock(body, end, handler, "java/lang/Exception");
		method.visitInsn(ACONST_NULL);
		method.visitVarInsn(ASTORE, CURRENT);
		method.visitVarInsn(ILOAD, ENTRY);
		method.visitTableSwitchInsn(0, labels.length - 1, invalid, labels);
		method.visitLabel(body);

		for (int index = 0; index < items.size(); index++) {
			Item item = items.get(index);
			TriggerItem adjacent = index + 1 < items.size() ? items.get(index + 1).node() : null;
			method.visitLabel(labels[index]);
			Optimization optimization = optimizations.get(item.node());
			emitter.start(item.node(), optimization == null || !optimization.handlesOriginalExposure());
			if (optimization != null) {
				optimization.emit(emitter);
				optimized.add(item.node());
			} else {
				emitter.walkCurrent();
			}

			if (emitter.fixedSuccessor) {
				if (adjacent == null || adjacent != emitter.successor) {
					returnOrJump(emitter, targets, emitter.successor);
				}
				continue;
			}

			// Lexical successors predict fast jumps. The actual cursor remains authoritative.
			TriggerItem regionExit = lexicalSuccessor(items, emitter.regionTail);
			method.visitVarInsn(ASTORE, NEXT);
			if (adjacent != null && (item.expects(adjacent) || adjacent == regionExit)) {
				Label cold = new Label();
				method.visitVarInsn(ALOAD, NEXT);
				emitter.loadConstant(adjacent, TriggerItem.class);
				method.visitJumpInsn(IF_ACMPNE, cold);
				coldExits.add(new ColdExit(cold, item, adjacent, regionExit));
			} else {
				emitExits(emitter, targets, item, null, regionExit);
			}
		}
		for (ColdExit exit : coldExits) {
			method.visitLabel(exit.label());
			emitExits(emitter, targets, exit.item(), exit.adjacent(), exit.regionExit());
		}

		method.visitLabel(end);
		method.visitLabel(invalid);
		method.visitTypeInsn(NEW, "java/lang/IllegalArgumentException");
		method.visitInsn(DUP);
		method.visitLdcInsn("Invalid Skatalyst entry");
		method.visitMethodInsn(INVOKESPECIAL, "java/lang/IllegalArgumentException", "<init>",
			"(Ljava/lang/String;)V", false);
		method.visitInsn(ATHROW);

		method.visitLabel(handler);
		method.visitVarInsn(ASTORE, NEXT);
		method.visitTypeInsn(NEW, WALK_FAILURE);
		method.visitInsn(DUP);
		method.visitVarInsn(ALOAD, CURRENT);
		method.visitVarInsn(ALOAD, NEXT);
		method.visitMethodInsn(INVOKESPECIAL, WALK_FAILURE, "<init>",
			Type.getMethodDescriptor(Type.VOID_TYPE, TRIGGER_ITEM, Type.getType(Throwable.class)), false);
		method.visitInsn(ATHROW);
		Label methodEnd = new Label();
		method.visitLabel(methodEnd);
		method.visitMaxs(0, 0);
		method.visitEnd();
		writer.visitEnd();
		return new EncodedChunk(writer, emitter.bindings.constants, optimized, emitter.bindings.dependencies, methodEnd.getOffset());
	}

	private record EncodedChunk(ClassWriter writer, List<Object> constants, List<TriggerItem> optimized,
								List<BooleanSupplier> dependencies, int length) {
		private CompiledCode.Chunk link(ClassExporter.@Nullable Compilation export) {
			return (CompiledCode.Chunk) BytecodeCompiler.link(writer, constants, export, false);
		}
	}

	private static Object link(ClassWriter writer, List<Object> constants, ClassExporter.@Nullable Compilation export,
							   boolean scalarFunction) {
		byte[] bytes = writer.toByteArray();
		List<Object> classData = List.copyOf(constants);
		Object instance;
		try {
			MethodHandles.Lookup hidden = MethodHandles.lookup().defineHiddenClassWithClassData(bytes, classData, true);
			instance = hidden.lookupClass().getDeclaredConstructor().newInstance();
		} catch (ReflectiveOperationException exception) {
			throw new IllegalStateException("Could not link Skatalyst bytecode", exception);
		}
		if (export != null) export.write(bytes, classData, scalarFunction);
		return instance;
	}

	private static void writeConstructor(ClassWriter writer) {
		MethodVisitor method = writer.visitMethod(0, "<init>", "()V", null, null);
		method.visitCode();
		method.visitVarInsn(ALOAD, 0);
		method.visitMethodInsn(INVOKESPECIAL, "java/lang/Object", "<init>", "()V", false);
		method.visitInsn(RETURN);
		method.visitMaxs(0, 0);
		method.visitEnd();
	}

	private static void branchTo(Emitter emitter, Map<TriggerItem, Label> targets, @Nullable TriggerItem node) {
		Label target = targets.get(node);
		if (target == null) {
			return;
		}
		emitter.method.visitVarInsn(ALOAD, NEXT);
		emitter.loadConstant(node, TriggerItem.class);
		emitter.method.visitJumpInsn(IF_ACMPEQ, target);
	}

	private static @Nullable TriggerItem lexicalSuccessor(List<Item> items, @Nullable TriggerItem tail) {
		if (tail != null) {
			for (Item item : items) {
				if (item.node() == tail) {
					return item.following();
				}
			}
		}
		return null;
	}

	private static void emitExits(Emitter emitter, Map<TriggerItem, Label> targets, Item item,
								  @Nullable TriggerItem adjacent, @Nullable TriggerItem regionExit) {
		if (item.firstChild() != adjacent) {
			branchTo(emitter, targets, item.firstChild());
		}
		if (item.following() != adjacent && item.following() != item.firstChild()) {
			branchTo(emitter, targets, item.following());
		}
		if (item.exit() != adjacent && item.exit() != item.following() && item.exit() != item.firstChild()) {
			branchTo(emitter, targets, item.exit());
		}
		TriggerItem ancestor = item.ancestorExit();
		if (ancestor != adjacent && ancestor != item.exit() && ancestor != item.following() && ancestor != item.firstChild()) {
			branchTo(emitter, targets, ancestor);
		}
		if (regionExit != adjacent && !item.expects(regionExit)) {
			branchTo(emitter, targets, regionExit);
		}
		emitter.method.visitVarInsn(ALOAD, NEXT);
		emitter.method.visitInsn(ARETURN);
	}

	private static void returnOrJump(Emitter emitter, Map<TriggerItem, Label> targets, @Nullable TriggerItem node) {
		Label target = targets.get(node);
		if (target != null) {
			emitter.method.visitJumpInsn(GOTO, target);
			return;
		}
		if (node == null) {
			emitter.method.visitInsn(ACONST_NULL);
		} else {
			emitter.loadConstant(node, TriggerItem.class);
		}
		emitter.method.visitInsn(ARETURN);
	}

	private record Item(TriggerItem node, @Nullable TriggerItem firstChild, @Nullable TriggerItem following,
						@Nullable TriggerItem exit, @Nullable TriggerItem ancestorExit) {
		private boolean expects(TriggerItem item) {
			return item == firstChild || item == following || item == exit || item == ancestorExit;
		}
	}

	private record ColdExit(Label label, Item item, TriggerItem adjacent, @Nullable TriggerItem regionExit) {
	}

	@FunctionalInterface
	public interface Optimization {
		/**
		 * Emits a region that pushes its actual successor, or fixes its successor with {@link Emitter#finishAt}.
		 */
		void emit(Emitter emitter);

		default boolean handlesOriginalExposure() {
			return false;
		}

		static Optimization ownedExposure(Optimization code) {
			return new Optimization() {
				@Override
				public void emit(Emitter emitter) {
					code.emit(emitter);
				}

				@Override
				public boolean handlesOriginalExposure() {
					return true;
				}
			};
		}
	}

	private static final class ClassBindings {
		private final ClassWriter writer;
		private final List<Object> constants = new ArrayList<>();
		private final Map<Object, Integer> constantIndices = new IdentityHashMap<>();
		private final List<BooleanSupplier> dependencies = new ArrayList<>();
		private @Nullable Map<Object, Integer> localNameIndices;
		private int statementHelpers;
		private int functionVariants;

		private ClassBindings(ClassWriter writer) {
			this.writer = writer;
		}
	}

	public static final class Emitter {

		private final ClassBindings bindings;
		private final MethodVisitor method;
		private final MethodHandle walkHandle;
		private final int eventLocal;
		private int nextLocal;
		private boolean fixedSuccessor;
		private @Nullable TriggerItem successor;
		private @Nullable TriggerItem regionTail;
		private @Nullable TriggerItem preparedOriginal;

		private Emitter(ClassBindings bindings, MethodVisitor method, MethodHandle walkHandle, int eventLocal) {
			this.bindings = bindings;
			this.method = method;
			this.walkHandle = walkHandle;
			this.eventLocal = eventLocal;
		}

		private void start(TriggerItem item, boolean prepareOriginal) {
			nextLocal = NEXT + 1;
			fixedSuccessor = false;
			successor = null;
			regionTail = null;
			setCurrent(item);
			preparedOriginal = prepareOriginal ? item : null;
			if (prepareOriginal) {
				beforeOriginal(item);
			}
		}

		private void beforeOriginal(TriggerItem item) {
			if (item.skatalystHasOriginalContract()) {
				loadConstant(item, TriggerItem.class);
				loadEvent();
				method.visitMethodInsn(INVOKEVIRTUAL, TRIGGER_ITEM.getInternalName(), "skatalystBeforeOriginal",
					Type.getMethodDescriptor(Type.VOID_TYPE, EVENT_TYPE), false);
			} else if (item.skatalystExposesLocals()) {
				loadEvent();
				method.visitMethodInsn(INVOKESTATIC, Type.getInternalName(Skatalyst.class), "exposeLocals",
					Type.getMethodDescriptor(Type.VOID_TYPE, EVENT_TYPE), false);
			}
		}

		public void dependOn(BooleanSupplier active) {
			bindings.dependencies.add(active);
		}

		public MethodVisitor method() {
			return method;
		}

		public void loadEvent() {
			method.visitVarInsn(ALOAD, eventLocal);
		}

		public void loadConstant(Object value, Class<?> type) {
			loadConstant(value, type, bindings.constantIndices);
		}

		/**
		 * Emits a chunk-local statement method whose body leaves the actual successor on the stack.
		 */
		public void emitStatementHelper(Consumer<Emitter> body) {
			String name = "writeThrough$" + bindings.statementHelpers++;
			MethodVisitor helperMethod = bindings.writer.visitMethod(ACC_PRIVATE | ACC_STATIC, name, WRITE_THROUGH, null, null);
			Emitter helper = new Emitter(bindings, helperMethod, walkHandle, 0);
			helper.nextLocal = 1;
			// private static TriggerItem writeThrough$N(Event event) { return executeStatement(event); }
			helperMethod.visitCode();
			body.accept(helper);
			helperMethod.visitInsn(ARETURN);
			helperMethod.visitMaxs(0, 0);
			helperMethod.visitEnd();

			// TriggerItem next = writeThrough$N(event);
			loadEvent();
			method.visitMethodInsn(INVOKESTATIC, HIDDEN_NAME, name, WRITE_THROUGH, false);
		}

		/** Emits a separate scalar function variant with the same argument slots as the dispatcher. */
		public void emitFunctionVariant(Consumer<Emitter> body) {
			String name = "variant$" + bindings.functionVariants++;
			MethodVisitor variantMethod = bindings.writer.visitMethod(ACC_PRIVATE, name, INVOKE_FUNCTION, null, null);
			Emitter variant = new Emitter(bindings, variantMethod, walkHandle, EVENT);
			variant.nextLocal = DirectFunction.MAX_PARAMETERS + 1;
			variantMethod.visitCode();
			body.accept(variant);
			variantMethod.visitMaxs(0, 0);
			variantMethod.visitEnd();

			// return variant$N(first, second, third, fourth);
			for (int slot = 0; slot <= DirectFunction.MAX_PARAMETERS; slot++) {
				method.visitVarInsn(ALOAD, slot);
			}
			method.visitMethodInsn(INVOKESPECIAL, HIDDEN_FUNCTION, name, INVOKE_FUNCTION, false);
			method.visitInsn(ARETURN);
		}

		public void loadLocalName(String name) {
			loadLocalNameConstant(name, String.class);
		}

		/**
		 * Loads an immutable list of local variable names used by a write guard.
		 */
		public void loadScalarWriteNames(List<String> names) {
			loadLocalNameConstant(names, List.class);
		}

		private void loadLocalNameConstant(Object value, Class<?> type) {
			// Local variable lookups and write guards use the contents of these keys.
			if (bindings.localNameIndices == null) bindings.localNameIndices = new HashMap<>();
			loadConstant(value, type, bindings.localNameIndices);
		}

		private void loadConstant(Object value, Class<?> type, Map<Object, Integer> indices) {
			int index = indices.computeIfAbsent(value, ignored -> {
				int nextIndex = bindings.constants.size();
				bindings.constants.add(value);
				return nextIndex;
			});
			method.visitLdcInsn(new ConstantDynamic("_", Type.getDescriptor(type), CLASS_DATA, index));
		}

		public void setCurrent(TriggerItem item) {
			loadConstant(item, TriggerItem.class);
			method.visitVarInsn(ASTORE, CURRENT);
		}

		public void walkOriginal(TriggerItem item) {
			if (item != preparedOriginal) {
				beforeOriginal(item);
			}
			loadConstant(walkHandle, MethodHandle.class);
			loadConstant(item, TriggerItem.class);
			invokeWalk();
		}

		private void walkCurrent() {
			loadConstant(walkHandle, MethodHandle.class);
			method.visitVarInsn(ALOAD, CURRENT);
			invokeWalk();
		}

		private void invokeWalk() {
			loadEvent();
			method.visitMethodInsn(INVOKEVIRTUAL, HANDLE, "invokeExact", WALK, false);
		}

		public void finishAt(@Nullable TriggerItem node) {
			fixedSuccessor = true;
			successor = node;
		}

		public void loadActualNext(TriggerItem item) {
			loadConstant(item, TriggerItem.class);
			method.visitMethodInsn(INVOKEVIRTUAL, TRIGGER_ITEM.getInternalName(), "getActualNext",
				Type.getMethodDescriptor(TRIGGER_ITEM), false);
		}

		/**
		 * Loads the live successor of a compiled region ending at {@code tail}.
		 */
		public void loadRegionSuccessor(TriggerItem tail) {
			regionTail = tail;
			loadActualNext(tail);
		}

		public int newLocal(Type type) {
			int slot = nextLocal;
			nextLocal += type.getSize();
			return slot;
		}

		public void pushInt(int value) {
			if (value >= -1 && value <= 5) {
				method.visitInsn(ICONST_0 + value);
			} else if (value >= Byte.MIN_VALUE && value <= Byte.MAX_VALUE) {
				method.visitIntInsn(BIPUSH, value);
			} else if (value >= Short.MIN_VALUE && value <= Short.MAX_VALUE) {
				method.visitIntInsn(SIPUSH, value);
			} else {
				method.visitLdcInsn(value);
			}
		}
	}
}
