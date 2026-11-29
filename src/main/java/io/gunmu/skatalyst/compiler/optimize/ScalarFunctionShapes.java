package io.gunmu.skatalyst.compiler.optimize;

import io.gunmu.skatalyst.compiler.BytecodeCompiler.Emitter;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind;
import org.objectweb.asm.Label;
import org.objectweb.asm.Type;
import org.skriptlang.skript.common.function.Parameter;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

import static io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind.DECIMAL;
import static io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind.INTEGRAL;
import static org.objectweb.asm.Opcodes.*;

final class ScalarFunctionShapes {

	private ScalarFunctionShapes() {
	}

	static List<List<NumericKind>> plan(List<String> names, Parameter<?>[] parameters, Map<String, NumericKind> fixedKinds) {
		int arity = parameters.length;
		if (arity == 0) return List.of(List.of());
		boolean integral = INTEGRAL.canStoreDirectly();
		boolean decimal = DECIMAL.canStoreDirectly();
		List<List<NumericKind>> shapes = new ArrayList<>();
		for (int shape = 0; shape < 1 << arity; shape++) {
			List<NumericKind> kinds = new ArrayList<>(arity);
			for (int index = 0; index < arity; index++) {
				NumericKind kind = (shape & (1 << index)) == 0 ? INTEGRAL : DECIMAL;
				NumericKind fixed = fixedKinds.get(names.get(index));
				if (!(kind == INTEGRAL ? integral : decimal) || fixed != null && fixed != kind
					|| !parameters[index].type().isAssignableFrom(kind.boxed)) {
					break;
				}
				kinds.add(kind);
			}
			if (kinds.size() == arity) shapes.add(List.copyOf(kinds));
		}
		return shapes;
	}

	static void emit(Emitter emitter, List<List<NumericKind>> shapes, BiConsumer<Emitter, Integer> emitVariant, Label miss) {
		emit(emitter, shapes, 0, shapes.size(), shapes.getFirst().size() - 1, emitVariant, miss);
	}

	private static void emit(Emitter emitter, List<List<NumericKind>> shapes, int start, int end, int parameter,
							 BiConsumer<Emitter, Integer> emitVariant, Label miss) {
		if (parameter < 0) {
			var kinds = shapes.get(start);
			if (shapes.size() == 1 || kinds.stream().allMatch(kind -> kind == kinds.getFirst())) {
				emitVariant.accept(emitter, start);
			} else {
				emitter.emitFunctionVariant(body -> emitVariant.accept(body, start));
			}
			return;
		}
		/*
		 * if (argument instanceof Long) { ... } // Remaining integral shapes.
		 * else if (argument instanceof Double) { ... } // Remaining decimal shapes.
		 * else return null;
		 *
		 * Planning emits shapes in bit order. Testing the highest remaining bit splits
		 * the ordered range without computing a runtime mask.
		 */
		int firstDecimal = start;
		while (firstDecimal < end && shapes.get(firstDecimal).get(parameter) == INTEGRAL) {
			firstDecimal++;
		}
		var method = emitter.method();
		Label decimal = firstDecimal > start && firstDecimal < end ? new Label() : miss;
		if (firstDecimal > start) {
			method.visitVarInsn(ALOAD, parameter + 1);
			method.visitTypeInsn(INSTANCEOF, Type.getInternalName(INTEGRAL.boxed));
			method.visitJumpInsn(IFEQ, decimal);
			emit(emitter, shapes, start, firstDecimal, parameter - 1, emitVariant, miss);
		}
		if (firstDecimal < end) {
			if (decimal != miss) method.visitLabel(decimal);
			method.visitVarInsn(ALOAD, parameter + 1);
			method.visitTypeInsn(INSTANCEOF, Type.getInternalName(DECIMAL.boxed));
			method.visitJumpInsn(IFEQ, miss);
			emit(emitter, shapes, firstDecimal, end, parameter - 1, emitVariant, miss);
		}
	}
}
