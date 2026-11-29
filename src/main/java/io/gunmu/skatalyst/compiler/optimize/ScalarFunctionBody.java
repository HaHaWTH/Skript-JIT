package io.gunmu.skatalyst.compiler.optimize;

import ch.njol.skript.classes.Changer.ChangeMode;
import ch.njol.skript.conditions.CondCompare;
import ch.njol.skript.effects.EffChange;
import ch.njol.skript.effects.EffReturn;
import ch.njol.skript.lang.Expression;
import ch.njol.skript.lang.KeyProviderExpression;
import ch.njol.skript.lang.Trigger;
import ch.njol.skript.lang.TriggerItem;
import ch.njol.skript.lang.util.ConvertedExpression;
import ch.njol.skript.sections.SecConditional;
import io.gunmu.skatalyst.compiler.BytecodeCompiler.Emitter;
import io.gunmu.skatalyst.compiler.DirectFunction.ReturnConversion;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.CloneAssumptions;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.Slot;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Label;
import org.objectweb.asm.Type;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.objectweb.asm.Opcodes.*;

/**
 * A bounded function body whose speculative writes only touch the JVM invocation's own slots.
 */
final class ScalarFunctionBody {

	private static final Type OBJECT = Type.getType(Object.class);
	private final Map<String, NumericKind> inputKinds;
	private final CloneAssumptions cloning = new CloneAssumptions();
	private final List<Edge> edges = new ArrayList<>();
	private final List<SecConditional> arms = new ArrayList<>();
	private final List<Return> returns = new ArrayList<>();
	private int remaining = ScalarFunctionOptimization.MAX_OPERATIONS;
	private Block body;

	private ScalarFunctionBody(Map<String, NumericKind> inputKinds) {
		this.inputKinds = inputKinds;
	}

	static @Nullable ScalarFunctionBody plan(Trigger trigger, Map<String, NumericKind> parameters, Class<?> returnType) {
		var plan = new ScalarFunctionBody(parameters);
		plan.body = plan.block(trigger.skatalystItems(), new HashMap<>(parameters), null, false);
		if (plan.body == null || plan.body.fallsThrough || plan.returns.isEmpty()) return null;
		for (Return result : plan.returns) {
			Class<?> boxed = ScalarFunctionOptimization.boxType(result.value);
			if (result.conversion != null && plan.returns.size() == 1) continue;
			if (!returnType.isAssignableFrom(boxed)
				|| result.conversion != null && !result.conversion.expression().skatalystIsIdentityFor(boxed))
				return null;
		}
		return plan;
	}

	@Nullable ReturnConversion conversion() {
		return returns.size() == 1 ? returns.getFirst().conversion : null;
	}

	private @Nullable Block block(List<TriggerItem> items, Map<String, NumericKind> defined, @Nullable TriggerItem join,
								  boolean rewritesTail) {
		if (items.size() > remaining) return null;
		List<Statement> statements = new ArrayList<>();
		boolean fallsThrough = true;
		int index = 0;
		for (; index < items.size() && fallsThrough; index++) {
			TriggerItem item = items.get(index);
			if (item.skatalystExposesLocals() || --remaining < 0) return null;
			if (item.getClass() == EffReturn.class) {
				var result = result((EffReturn) item, defined);
				if (result == null) return null;
				returns.add(result);
				statements.add(result);
				fallsThrough = false;
			} else if (item.getClass() == EffChange.class) {
				edge(items, index, join, rewritesTail);
				var change = ((EffChange) item).skatalystChange();
				String name = CoreOptimizations.scalarLocal(change.target());
				if (name == null || change.mode() != ChangeMode.SET && !defined.containsKey(name)) return null;
				var assignment = NumericExpression.change(change.mode(), name, change.source(), defined::get, null, null);
				if (assignment == null) return null;
				NumericExpression value = assignment.value();
				// A stored integral slot has a Long box. An Integer constant can still be a delta or a return.
				if (ScalarFunctionOptimization.boxType(value) != value.kind().boxed || !value.kind().writesWithoutConversion()
					|| !cloning.requireNoCloner(ScalarFunctionOptimization.boxType(assignment.source()))) return null;
				remaining -= value.nodes() - 1;
				if (remaining < 0) return null;
				defined.put(name, value.kind());
				statements.add(new Assignment(name, value));
			} else if (item.getClass() == SecConditional.class) {
				int first = index;
				while (index + 1 < items.size() && items.get(index + 1).getClass() == SecConditional.class) {
					var next = (SecConditional) items.get(index + 1);
					if (!next.skatalystIsElse() && next.skatalystElseIfComparison() == null) break;
					index++;
					if (next.skatalystIsElse()) break;
				}
				remaining -= index - first;
				if (remaining < 0) return null;
				TriggerItem after = index + 1 < items.size() ? items.get(index + 1) : join;
				List<Arm> alternatives = new ArrayList<>();
				Map<String, NumericKind> common = null;
				for (int armIndex = first; armIndex <= index; armIndex++) {
					var section = (SecConditional) items.get(armIndex);
					if (section.skatalystExposesLocals()) return null;
					edge(items, armIndex, join, rewritesTail);
					NumericCondition condition = null;
					if (armIndex == first || !section.skatalystIsElse()) {
						var compare = armIndex == first ? section.skatalystSimpleIfComparison() : section.skatalystElseIfComparison();
						condition = condition(compare, defined);
						if (condition == null) return null;
					}
					int branch = arms.size();
					arms.add(section);
					Map<String, NumericKind> armLocals = new HashMap<>(defined);
					Block children = block(section.skatalystItems(), armLocals, after, true);
					if (children == null) return null;
					alternatives.add(new Arm(branch, condition, children));
					if (children.fallsThrough) common = intersect(common, armLocals);
				}
				if (alternatives.getLast().condition != null) common = intersect(common, defined);
				fallsThrough = common != null;
				if (fallsThrough) {
					defined.clear();
					defined.putAll(common);
				}
				statements.add(new Branch(alternatives, fallsThrough ? Map.copyOf(defined) : Map.of()));
			} else {
				return null;
			}
		}
		// Branch entry calls last.setNext even when a prior return makes that lexical tail unreachable.
		if (rewritesTail && index < items.size()) return null;
		return new Block(statements, fallsThrough);
	}

	private void edge(List<TriggerItem> items, int index, @Nullable TriggerItem join, boolean rewritesTail) {
		if (index + 1 < items.size()) {
			edges.add(new Edge(items.get(index), items.get(index + 1)));
		} else if (!rewritesTail) {
			edges.add(new Edge(items.get(index), join));
		}
	}

	private static Map<String, NumericKind> intersect(@Nullable Map<String, NumericKind> common, Map<String, NumericKind> arm) {
		if (common == null) return new HashMap<>(arm);
		common.entrySet().retainAll(arm.entrySet());
		return common;
	}

	private @Nullable NumericCondition condition(@Nullable CondCompare compare, Map<String, NumericKind> defined) {
		var binary = compare == null ? null : compare.skatalystComparison();
		if (binary == null) return null;
		var left = NumericExpression.parse(binary.first(), defined::get, null, null);
		var right = NumericExpression.parse(binary.second(), defined::get, null, null);
		var condition = NumericCondition.plan(compare, left, right);
		if (condition == null) return null;
		remaining -= condition.left().nodes() + condition.right().nodes();
		return remaining < 0 ? null : condition;
	}

	private @Nullable Return result(EffReturn item, Map<String, NumericKind> defined) {
		Expression<?> expression = item.skatalystScalarValue();
		if (expression == null || KeyProviderExpression.canReturnKeys(expression)) return null;
		var conversion = expression.getClass() == ConvertedExpression.class ? (ConvertedExpression<?, ?>) expression : null;
		var input = conversion == null ? expression : conversion.skatalystInput();
		var value = NumericExpression.parse(input, defined::get, null, null);
		if (value == null) return null;
		remaining -= value.nodes() - 1;
		return remaining < 0 ? null : new Return(value, conversion == null ? null : new ReturnConversion(item, conversion));
	}

	void emit(Emitter emitter, Map<String, Slot> parameters) {
		Label fallback = new Label();
		// if (a live successor changed || a source has a cloner) return null;
		// int taken = 0;  // Branch rewrites are applied once the result is known.
		for (Edge edge : edges) {
			if (edge.next == null) {
				emitter.loadActualNext(edge.from);
				emitter.method().visitJumpInsn(IFNONNULL, fallback);
			} else {
				CoreOptimizations.guardSuccessor(emitter, edge.from, edge.next, fallback);
			}
		}
		cloning.guard(emitter, fallback);
		int taken = -1;
		if (!arms.isEmpty()) {
			taken = emitter.newLocal(Type.INT_TYPE);
			emitter.pushInt(0);
			emitter.method().visitVarInsn(ISTORE, taken);
		}
		Map<Local, Slot> assigned = new HashMap<>();
		inputKinds.forEach((name, kind) -> assigned.put(new Local(name, kind), parameters.get(name)));
		var code = new Code(emitter, fallback, List.copyOf(arms), taken, assigned);
		body.emit(code, parameters);
		ScalarFunctionOptimization.emitMiss(emitter, fallback);
	}

	private record Edge(TriggerItem from, @Nullable TriggerItem next) {
	}

	private record Local(String name, NumericKind kind) {
	}

	private record Code(Emitter emitter, Label fallback, List<SecConditional> arms, int taken,
						Map<Local, Slot> assigned) {
		Slot slot(String name, NumericKind kind) {
			return assigned.computeIfAbsent(new Local(name, kind),
				key -> new Slot(emitter.newLocal(kind.type), -1, emitter.newLocal(OBJECT)));
		}
	}

	private interface Statement {
		void emit(Code code, Map<String, Slot> slots);
	}

	private record Block(List<Statement> statements, boolean fallsThrough) {
		void emit(Code code, Map<String, Slot> slots) {
			for (Statement statement : statements) {
				statement.emit(code, slots);
			}
		}
	}

	private record Assignment(String name, NumericExpression value) implements Statement {
		@Override
		public void emit(Code code, Map<String, Slot> slots) {
			Emitter emitter = code.emitter;
			Slot target = code.slot(name, value.kind());
			value.emit(emitter, slots, -1, code.fallback);
			emitter.method().visitVarInsn(value.kind().storeOpcode(), target.value());
			if (value instanceof NumericExpression.Read || value instanceof NumericExpression.Constant) {
				NumericCondition.loadReference(emitter, slots, value);
			} else {
				emitter.method().visitInsn(ACONST_NULL);
			}
			emitter.method().visitVarInsn(ASTORE, target.reference());
			slots.put(name, target);
		}
	}

	private record Return(NumericExpression value, @Nullable ReturnConversion conversion) implements Statement {
		@Override
		public void emit(Code code, Map<String, Slot> slots) {
			Emitter emitter = code.emitter;
			ScalarFunctionOptimization.emitResult(emitter, slots, value, code.fallback);
			if (!code.arms.isEmpty()) {
				// Object result = boxedValue; enterBranches(arms, taken); return result;
				emitter.loadConstant(code.arms, List.class);
				emitter.method().visitVarInsn(ILOAD, code.taken);
				emitter.method().visitMethodInsn(INVOKESTATIC, Type.getInternalName(ScalarFunctionOptimization.class),
					"enterBranches", Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(List.class), Type.INT_TYPE), false);
			}
			emitter.method().visitInsn(ARETURN);
		}
	}

	private record Arm(int index, @Nullable NumericCondition condition, Block body) {
	}

	private record Branch(List<Arm> arms, Map<String, NumericKind> after) implements Statement {
		@Override
		public void emit(Code code, Map<String, Slot> slots) {
			Emitter emitter = code.emitter;
			Label done = new Label();
			/*
			 * if (condition) {
			 *     taken |= 1 << arm;
			 *     // Run local assignments, or return an evaluated scalar.
			 * } else { ... }
			 * The lexical join sees only local types established on every path that reaches it.
			 */
			for (Arm arm : arms) {
				Label skip = new Label();
				if (arm.condition != null) arm.condition.jumpIfFalse(emitter, slots, -1, skip);
				emitter.method().visitVarInsn(ILOAD, code.taken);
				emitter.pushInt(1 << arm.index);
				emitter.method().visitInsn(IOR);
				emitter.method().visitVarInsn(ISTORE, code.taken);
				arm.body.emit(code, new LinkedHashMap<>(slots));
				if (arm != arms.getLast() && arm.body.fallsThrough) emitter.method().visitJumpInsn(GOTO, done);
				emitter.method().visitLabel(skip);
			}
			emitter.method().visitLabel(done);
			for (var local : after.entrySet()) {
				Slot assigned = code.assigned.get(new Local(local.getKey(), local.getValue()));
				if (assigned != null) slots.put(local.getKey(), assigned);
			}
		}
	}
}
