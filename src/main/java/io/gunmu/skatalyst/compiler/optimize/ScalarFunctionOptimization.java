package io.gunmu.skatalyst.compiler.optimize;

import ch.njol.skript.effects.EffReturn;
import ch.njol.skript.lang.KeyProviderExpression;
import ch.njol.skript.lang.Trigger;
import ch.njol.skript.lang.util.ConvertedExpression;
import ch.njol.skript.sections.SecConditional;
import io.gunmu.skatalyst.addon.ParsedBinding.NumericCall;
import io.gunmu.skatalyst.compiler.BytecodeCompiler;
import io.gunmu.skatalyst.compiler.BytecodeCompiler.Emitter;
import io.gunmu.skatalyst.compiler.DirectFunction;
import io.gunmu.skatalyst.compiler.DirectFunction.ReturnConversion;
import io.gunmu.skatalyst.compiler.debug.ClassExporter;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.Slot;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Label;
import org.objectweb.asm.Type;
import org.skriptlang.skript.common.function.Parameter;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

import static org.objectweb.asm.Opcodes.*;

/**
 * Compiles a short scalar script function from its evaluated positional arguments.
 */
@ApiStatus.Internal
public final class ScalarFunctionOptimization {

	static final int MAX_OPERATIONS = 24;

	private ScalarFunctionOptimization() {
	}

	public static @Nullable DirectFunction compile(Trigger trigger, ClassExporter.@Nullable Compilation export) {
		var signature = trigger.skatalystSite().functionSignature();
		if (signature == null || signature.returnType() == null || signature.returnType().isArray()
			|| trigger.skatalystItems().isEmpty() || trigger.getActualNext() != null) return null;
		Parameter<?>[] parameters = signature.parameters().all();
		if (parameters.length > DirectFunction.MAX_PARAMETERS) return null;
		List<String> names = new ArrayList<>(parameters.length);
		Set<String> foldedNames = new HashSet<>(parameters.length);
		for (Parameter<?> parameter : parameters) {
			if (!parameter.isSingle() || !parameter.modifiers().isEmpty()) return null;
			// A config reload can fold two parsed parameter names into the same local variable
			if (!foldedNames.add(parameter.name().toLowerCase(Locale.ENGLISH))) return null;
			names.add(parameter.name());
		}
		if (trigger.skatalystItems().size() == 1 && trigger.skatalystItems().getFirst().getClass() == EffReturn.class) {
			return compileReturn((EffReturn) trigger.skatalystItems().getFirst(), names, parameters, signature.returnType(), export);
		}
		return compileBody(trigger, names, parameters, signature.returnType(), export);
	}

	private static @Nullable DirectFunction compileReturn(EffReturn statement, List<String> names, Parameter<?>[] parameters,
														  Class<?> returnType, ClassExporter.@Nullable Compilation export) {
		var expression = statement.skatalystScalarValue();
		if (!CoreOptimizations.numericCandidate(statement) || expression == null || KeyProviderExpression.canReturnKeys(expression)) {
			return null;
		}
		var conversion = expression.getClass() == ConvertedExpression.class ? (ConvertedExpression<?, ?>) expression : null;
		var input = conversion == null ? expression : conversion.skatalystInput();
		Map<String, NumericKind> fixedKinds = new LinkedHashMap<>();
		if (!CoreOptimizations.inferNumericOperands(statement, fixedKinds)) return null;
		List<List<NumericKind>> shapes = new ArrayList<>();
		List<NumericExpression> values = new ArrayList<>();
		Set<NumericCall> intrinsics = new LinkedHashSet<>();
		for (var shape : ScalarFunctionShapes.plan(names, parameters, fixedKinds)) {
			Map<String, NumericKind> kinds = parameterKinds(names, shape);
			NumericExpression value = NumericExpression.parse(input, kinds::get, null, statement.skatalystBinding());
			if (value == null || value.nodes() > MAX_OPERATIONS || conversion == null && !returnType.isAssignableFrom(boxType(value))) {
				continue;
			}
			if (!CoreOptimizations.retainNumericIntrinsics(statement, intrinsics, value, null)) continue;
			shapes.add(shape);
			values.add(value);
		}
		if (shapes.isEmpty()) return null;
		var returnConversion = conversion == null ? null : new ReturnConversion(statement, conversion);
		return BytecodeCompiler.compileFunction(List.copyOf(names), returnConversion, emitter -> {
			Label miss = new Label();
			CoreOptimizations.guardNumericIntrinsics(emitter, intrinsics, miss);
			ScalarFunctionShapes.emit(emitter, shapes, (variant, index) -> {
				Label fallback = new Label();
				NumericExpression value = values.get(index);
				if (value instanceof NumericExpression.Read read) {
					variant.method().visitVarInsn(ALOAD, names.indexOf(read.name()) + 1);
				} else {
					var slots = unboxParameters(variant, names, shapes.get(index), false);
					emitResult(variant, slots, value, fallback);
				}
				variant.method().visitInsn(ARETURN);
				if (value.needsExit()) emitMiss(variant, fallback);
			}, miss);
			emitMiss(emitter, miss);
		}, export);
	}

	private static @Nullable DirectFunction compileBody(Trigger trigger, List<String> names, Parameter<?>[] parameters,
														Class<?> returnType, ClassExporter.@Nullable Compilation export) {
		List<List<NumericKind>> shapes = new ArrayList<>();
		List<ScalarFunctionBody> bodies = new ArrayList<>();
		for (var shape : ScalarFunctionShapes.plan(names, parameters, Map.of())) {
			var body = ScalarFunctionBody.plan(trigger, parameterKinds(names, shape), returnType);
			if (body != null) {
				shapes.add(shape);
				bodies.add(body);
			}
		}
		if (bodies.isEmpty()) return null;
		return BytecodeCompiler.compileFunction(List.copyOf(names), bodies.getFirst().conversion(), emitter -> {
			Label miss = new Label();
			ScalarFunctionShapes.emit(emitter, shapes, (variant, index) -> {
				var slots = unboxParameters(variant, names, shapes.get(index), true);
				bodies.get(index).emit(variant, slots);
			}, miss);
			emitMiss(emitter, miss);
		}, export);
	}

	private static Map<String, NumericKind> parameterKinds(List<String> names, List<NumericKind> shape) {
		Map<String, NumericKind> kinds = new LinkedHashMap<>();
		for (int index = 0; index < names.size(); index++) {
			kinds.put(names.get(index), shape.get(index));
		}
		return kinds;
	}

	private static Map<String, Slot> unboxParameters(Emitter emitter, List<String> names, List<NumericKind> kinds, boolean keepBoxes) {
		Map<String, Slot> slots = new LinkedHashMap<>();
		// long value = ((Long) argument).longValue();  // Double arguments use doubleValue().
		// A body that copies or returns the local can reuse the original boxed argument.
		for (int index = 0; index < names.size(); index++) {
			NumericKind kind = kinds.get(index);
			int argument = index + 1;
			Slot slot = new Slot(emitter.newLocal(kind.type), -1, keepBoxes ? argument : -1);
			slots.put(names.get(index), slot);
			String boxed = Type.getInternalName(kind.boxed);
			emitter.method().visitVarInsn(ALOAD, argument);
			emitter.method().visitTypeInsn(CHECKCAST, boxed);
			emitter.method().visitMethodInsn(INVOKEVIRTUAL, boxed, kind == NumericKind.INTEGRAL ? "longValue" : "doubleValue",
				Type.getMethodDescriptor(kind.type), false);
			emitter.method().visitVarInsn(kind.storeOpcode(), slot.value());
		}
		return slots;
	}

	static Class<?> boxType(NumericExpression value) {
		return value instanceof NumericExpression.Constant constant ? constant.value().getClass() : value.kind().boxed;
	}

	static void emitResult(Emitter emitter, Map<String, Slot> slots, NumericExpression value, Label fallback) {
		if (value instanceof NumericExpression.Read || value instanceof NumericExpression.Constant) {
			NumericCondition.loadReference(emitter, slots, value);
		} else {
			value.emit(emitter, slots, -1, fallback);
			NumericKind kind = value.kind();
			emitter.method().visitMethodInsn(INVOKESTATIC, Type.getInternalName(kind.boxed), "valueOf",
				Type.getMethodDescriptor(Type.getType(kind.boxed), kind.type), false);
		}
	}

	static void emitMiss(Emitter emitter, Label miss) {
		emitter.method().visitLabel(miss);
		emitter.method().visitInsn(ACONST_NULL);
		emitter.method().visitInsn(ARETURN);
	}

	/**
	 * Applies the original branch-tail rewrites once the numeric body has a return value.
	 */
	public static void enterBranches(List<SecConditional> branches, int taken) {
		for (int index = 0; index < branches.size(); index++) {
			if ((taken & (1 << index)) != 0) branches.get(index).skatalystEnterBranch();
		}
	}
}
