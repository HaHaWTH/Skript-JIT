package io.gunmu.skatalyst.compiler.optimize;

import ch.njol.skript.classes.data.DefaultComparators;
import ch.njol.skript.conditions.CondCompare;
import io.gunmu.skatalyst.compiler.BytecodeCompiler.Emitter;
import io.gunmu.skatalyst.compiler.control.ComparisonOptimizations;
import io.gunmu.skatalyst.compiler.optimize.NumericExpression.Binary;
import io.gunmu.skatalyst.compiler.optimize.NumericExpression.Constant;
import io.gunmu.skatalyst.compiler.optimize.NumericExpression.IntrinsicCall;
import io.gunmu.skatalyst.compiler.optimize.NumericExpression.Read;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.Slot;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import org.skriptlang.skript.lang.comparator.Comparators;
import org.skriptlang.skript.lang.comparator.Relation;

import java.util.Map;

import static io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind.INTEGRAL;
import static org.objectweb.asm.Opcodes.*;

record NumericCondition(NumericExpression left, NumericExpression right, Relation failed, boolean longs,
                        boolean identity) {

	static @Nullable NumericCondition plan(CondCompare compare, @Nullable NumericExpression left, @Nullable NumericExpression right) {
		var comparison = compare.skatalystComparison();
		if (comparison == null || left == null || right == null
			|| left instanceof Binary || right instanceof Binary || left.needsExit() || right.needsExit()) {
			return null;
		}
		Class<?> first = comparisonType(left);
		Class<?> second = comparisonType(right);
		boolean dynamic = comparison.comparator() == null;
		if ((dynamic ? Comparators.getComparator(first, second) : comparison.comparator()) != DefaultComparators.NUMBERS) {
			return null;
		}
		boolean identity = dynamic && first == Double.class && second == Double.class;
		if (identity && (left instanceof IntrinsicCall || right instanceof IntrinsicCall)) return null;
		Relation failed = compare.isNegated() ? comparison.relation() : comparison.relation().getInverse();
		return new NumericCondition(left, right, failed, first == Long.class && second == Long.class, identity);
	}

	private static Class<?> comparisonType(NumericExpression value) {
		return value instanceof Constant constant ? constant.value().getClass() : value.kind().boxed;
	}

	void jumpIfFalse(Emitter emitter, Map<String, Slot> slots, int iteration, Label target) {
		MethodVisitor method = emitter.method();
		if (longs) {
			left.emit(emitter, slots, iteration, null);
			right.emit(emitter, slots, iteration, null);
			ComparisonOptimizations.jumpIfLongRelation(method, failed, target);
			return;
		}
		/*
		 * Example for two Double operands when the comparison observes boxed identity.
		 * Relation actual = Double.isNaN(leftValue) && leftBox == rightBox
		 *     ? Relation.EQUAL : DefaultComparators.compareDoubles(leftValue, rightValue);
		 * if (failed.isImpliedBy(actual)) {
		 *     break condition;
		 * }
		 */
		Label done = new Label();
		if (identity) {
			Label ordinary = new Label();
			left.emit(emitter, slots, iteration, null);
			method.visitMethodInsn(INVOKESTATIC, "java/lang/Double", "isNaN", "(D)Z", false);
			method.visitJumpInsn(IFEQ, ordinary);
			loadReference(emitter, slots, left);
			loadReference(emitter, slots, right);
			method.visitJumpInsn(IF_ACMPEQ, failed.isImpliedBy(Relation.EQUAL) ? target : done);
			method.visitLabel(ordinary);
		}
		Type relation = Type.getType(Relation.class);
		emitter.loadConstant(failed, Relation.class);
		left.emit(emitter, slots, iteration, null);
		if (left.kind() == INTEGRAL) method.visitInsn(L2D);
		right.emit(emitter, slots, iteration, null);
		if (right.kind() == INTEGRAL) method.visitInsn(L2D);
		method.visitMethodInsn(INVOKESTATIC, Type.getInternalName(DefaultComparators.class), "compareDoubles",
			Type.getMethodDescriptor(relation, Type.DOUBLE_TYPE, Type.DOUBLE_TYPE), false);
		method.visitMethodInsn(INVOKEVIRTUAL, relation.getInternalName(), "isImpliedBy",
			Type.getMethodDescriptor(Type.BOOLEAN_TYPE, relation), false);
		method.visitJumpInsn(IFNE, target);
		method.visitLabel(done);
	}

	static void loadReference(Emitter emitter, Map<String, Slot> slots, NumericExpression value) {
		if (value instanceof Constant constant) {
			emitter.loadConstant(constant.value(), Object.class);
		} else {
			Read read = (Read) value;
			slots.get(read.name()).loadBox(emitter.method(), read.kind());
		}
	}
}
