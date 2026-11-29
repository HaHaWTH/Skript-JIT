package io.gunmu.skatalyst.compiler.optimize;

import ch.njol.skript.conditions.CondCompare;
import ch.njol.skript.effects.EffChange;
import ch.njol.skript.expressions.arithmetic.ExprArithmetic;
import ch.njol.skript.lang.TriggerItem;
import ch.njol.skript.sections.SecConditional;
import io.gunmu.skatalyst.addon.ParsedBinding.NumericCall;
import io.gunmu.skatalyst.compiler.BytecodeCompiler;
import io.gunmu.skatalyst.compiler.BytecodeCompiler.Emitter;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.gunmu.skatalyst.compiler.optimize.NumericRegion.EVENT;
import static io.gunmu.skatalyst.compiler.optimize.NumericRegion.ITEM;
import static org.objectweb.asm.Opcodes.*;

final class ScalarArithmeticOptimization {
	private ScalarArithmeticOptimization() {
	}

	static void collect(List<TriggerItem> items, Map<TriggerItem, BytecodeCompiler.Optimization> result) {
		int start = 0;
		while (start < items.size()) {
			int end = start;
			while (end < items.size() && end - start < NumericRegion.MAX_NODES && candidate(items.get(end))) {
				end++;
			}
			// Retain the longest prefix compatible with one set of primitive slots.
			while (end > start) {
				List<TriggerItem> changes = items.subList(start, end);
				if (changes.stream().noneMatch(ScalarArithmeticOptimization::arithmetic)) {
					break;
				}
				TriggerItem following = end < items.size() ? items.get(end) : null;
				CondCompare compare = comparison(following);
				var plans = NumericRegion.plans(null, changes, compare, compare == null ? null : following);
				if (plans.isEmpty() && compare != null) {
					plans = NumericRegion.plans(null, changes, null, null);
					compare = null;
				}
				if (!plans.isEmpty()) {
					TriggerItem first = changes.getFirst();
					TriggerItem last = changes.getLast();
					result.put(first, plan(first, last, plans, compare == null ? null : following));
					start = end - 1;
					break;
				}
				end--;
			}
			start++;
		}
	}

	private static boolean candidate(TriggerItem item) {
		if (item.getClass() != EffChange.class || !CoreOptimizations.numericCandidate(item)) {
			return false;
		}
		var change = ((EffChange) item).skatalystChange();
		if (CoreOptimizations.scalarLocal(change.target()) == null || change.source() == null) {
			return false;
		}
		return switch (change.mode()) {
			case SET, ADD, REMOVE -> change.source().getClass() == ExprArithmetic.class
				|| NumericSlots.literal(change.source()) != null || CoreOptimizations.scalarLocal(change.source()) != null
				|| CoreOptimizations.hasNumericIntrinsics(item);
			default -> false;
		};
	}

	private static boolean arithmetic(TriggerItem item) {
		var change = ((EffChange) item).skatalystChange();
		return switch (change.mode()) {
			case ADD, REMOVE -> true;
			default ->
				change.source().getClass() == ExprArithmetic.class || CoreOptimizations.hasNumericIntrinsics(item);
		};
	}

	private static @Nullable CondCompare comparison(@Nullable TriggerItem following) {
		if (following == null || !CoreOptimizations.numericCandidate(following)) return null;
		if (following.getClass() == CondCompare.class) return (CondCompare) following;
		return following.getClass() == SecConditional.class ? ((SecConditional) following).skatalystSimpleIfComparison() : null;
	}

	private static BytecodeCompiler.Optimization plan(TriggerItem first, TriggerItem last, List<NumericRegion> plans, @Nullable TriggerItem comparison) {
		Set<NumericCall> intrinsics = CoreOptimizations.numericIntrinsics(plans);
		var immediate = NumericStatementOptimization.plan((EffChange) first);
		BytecodeCompiler.Optimization optimization = emitter -> {
			MethodVisitor method = emitter.method();
			Label miss = new Label();
			Label noBatch = immediate == null ? miss : new Label();
			Label done = new Label();
			CoreOptimizations.guardNumericIntrinsics(emitter, intrinsics, miss);
			NumericRegion region = plans.getFirst();
			region.edges.forEach((item, next) -> CoreOptimizations.guardSuccessor(emitter, item, next, miss));
			if (comparison != null) {
				CoreOptimizations.guardSuccessor(emitter, last, comparison, miss);
			}
			CoreOptimizations.guardScalarWrites(emitter, List.copyOf(region.writes.keySet()), noBatch);
			var inputs = NumericRegion.sharedInputs(plans, emitter);
			for (NumericRegion variant : plans) {
				Label nextKind = new Label();
				var code = variant.enter(emitter, inputs, variant == region, -1, nextKind, null, null);
				variant.cloning.guard(emitter, miss);
				variant.emitBody(code);
				int cursor = code.exitCursor();
				NumericSlots.emitSpill(emitter, code.slots(), variant.writes);
				Label finished = new Label();
				/*
				 * if (cursor == first) {
				 *     next = TriggerItem.skatalystStep(first, event);
				 * } else if (cursor != null) {
				 *     next = cursor;
				 * } else {
				 *     // Use the successor of the last assignment or the fused comparison.
				 * }
				 * Stepping the first item prevents a retry of the same overflowing region.
				 */
				method.visitVarInsn(ALOAD, cursor);
				method.visitJumpInsn(IFNULL, finished);
				method.visitVarInsn(ALOAD, cursor);
				emitter.loadConstant(first, TriggerItem.class);
				method.visitJumpInsn(IF_ACMPEQ, miss);
				method.visitVarInsn(ALOAD, cursor);
				method.visitJumpInsn(GOTO, done);
				method.visitLabel(finished);
				if (comparison == null) {
					emitter.loadRegionSuccessor(last);
				} else {
					Label failed = new Label();
					variant.jumpIfFalse(code, failed);
					continuation(emitter, comparison, true);
					method.visitJumpInsn(GOTO, done);
					method.visitLabel(failed);
					continuation(emitter, comparison, false);
				}
				method.visitJumpInsn(GOTO, done);
				method.visitLabel(nextKind);
				if (variant == region && inputs != null) {
					inputs.readRemainingAfterMiss(emitter);
				}
			}
			method.visitLabel(miss);
			emitter.walkOriginal(first);
			if (immediate != null) {
				method.visitJumpInsn(GOTO, done);
				method.visitLabel(noBatch);
				immediate.emit(emitter);
			}
			method.visitLabel(done);
		};
		return intrinsics.isEmpty() ? optimization : BytecodeCompiler.Optimization.ownedExposure(optimization);
	}

	private static void continuation(Emitter emitter, TriggerItem comparison, boolean passed) {
		/*
		 * The comparison kind and pass flag are fixed during emission.
		 * if (comparison instanceof CondCompare condition) {
		 *     next = condition.skatalystContinuation(event, passed);
		 * } else {
		 *     SecConditional section = (SecConditional) comparison;
		 *     next = passed ? section.skatalystEnterBranch() : section.getActualNext();
		 * }
		 */
		if (comparison instanceof CondCompare) {
			emitter.loadConstant(comparison, CondCompare.class);
			emitter.loadEvent();
			emitter.pushInt(passed ? 1 : 0);
			emitter.method().visitMethodInsn(INVOKEVIRTUAL, Type.getInternalName(CondCompare.class), "skatalystContinuation",
				Type.getMethodDescriptor(ITEM, EVENT, Type.BOOLEAN_TYPE), false);
		} else if (passed) {
			emitter.loadConstant(comparison, SecConditional.class);
			emitter.method().visitMethodInsn(INVOKEVIRTUAL, Type.getInternalName(SecConditional.class), "skatalystEnterBranch",
				Type.getMethodDescriptor(ITEM), false);
		} else {
			emitter.loadActualNext(comparison);
		}
	}
}
