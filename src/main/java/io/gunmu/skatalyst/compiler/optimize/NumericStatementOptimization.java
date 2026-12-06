package io.gunmu.skatalyst.compiler.optimize;

import ch.njol.skript.classes.Changer.ChangeMode;
import ch.njol.skript.effects.EffChange;
import ch.njol.skript.expressions.arithmetic.ArithmeticChain;
import ch.njol.skript.expressions.arithmetic.ArithmeticExpressionInfo;
import ch.njol.skript.expressions.arithmetic.ArithmeticGettable;
import ch.njol.skript.expressions.arithmetic.ExprArithmetic;
import ch.njol.skript.lang.Expression;
import ch.njol.skript.lang.Variable;
import ch.njol.skript.lang.function.ExprFunctionCall;
import ch.njol.skript.lang.util.ConvertedExpression;
import ch.njol.skript.variables.Variables;
import io.gunmu.skatalyst.compiler.BytecodeCompiler;
import io.gunmu.skatalyst.compiler.BytecodeCompiler.Emitter;
import io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind;
import org.bukkit.event.Event;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Label;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Type;
import org.skriptlang.skript.lang.arithmetic.OperationInfo;
import org.skriptlang.skript.lang.arithmetic.Operator;

import java.util.List;

import static io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind.DECIMAL;
import static io.gunmu.skatalyst.compiler.optimize.NumericSlots.NumericKind.INTEGRAL;
import static org.objectweb.asm.Opcodes.*;

/**
 * An individual scalar change whose reads and write remain visible through the event's local map.
 */
@ApiStatus.Internal
public final class NumericStatementOptimization implements BytecodeCompiler.Optimization {

	private static final Type OBJECT = Type.getType(Object.class);
	private static final Type EVENT = Type.getType(Event.class);
	private static final Type VARIABLE = Type.getType(Variable.class);
	private static final List<Class<?>> BOXES = List.of(Long.class, Integer.class, Double.class);

	private final EffChange effect;
	private final Variable<?> target;
	private final String name;
	private final Expression<?> source;
	private final @Nullable Operator change;

	private NumericStatementOptimization(EffChange effect, Variable<?> target, String name, Expression<?> source,
										 @Nullable Operator change) {
		this.effect = effect;
		this.target = target;
		this.name = name;
		this.source = source;
		this.change = change;
	}

	static @Nullable NumericStatementOptimization plan(EffChange effect) {
		if (effect.skatalystExposesLocals()) return null;
		var change = effect.skatalystChange();
		String name = CoreOptimizations.scalarLocal(change.target());
		if (name == null || change.source() == null) return null;
		Operator operator = switch (change.mode()) {
			case ADD -> Operator.ADDITION;
			case REMOVE -> Operator.SUBTRACTION;
			default -> null;
		};
		if (operator == null && change.mode() != ChangeMode.SET) return null;
		if (operator != null && !hasBuiltinPairs(operator)) return null;

		Expression<?> source = change.source();
		Expression<?> inner = source;
		int budget = NumericRegion.MAX_NODES;
		while (inner.getClass() == ConvertedExpression.class) {
			if (--budget == 0) return null;
			inner = ((ConvertedExpression<?, ?>) inner).skatalystInput();
		}
		if (inner.getClass() == ExprArithmetic.class) {
			if (nodes(((ExprArithmetic<?, ?, ?>) inner).skatalystArithmetic(), budget) < 0) return null;
		} else if (NumericSlots.literal(inner) == null) {
			if (CoreOptimizations.scalarLocal(inner) == null) return null;
			if (operator == null && !Number.class.isAssignableFrom(source.getReturnType())) return null;
		}
		return new NumericStatementOptimization(effect, (Variable<?>) change.target(), name, source, operator);
	}

	private static Expression<?> unwrap(Expression<?> expression) {
		while (expression.getClass() == ConvertedExpression.class) {
			expression = ((ConvertedExpression<?, ?>) expression).skatalystInput();
		}
		return expression;
	}

	private static int nodes(ArithmeticGettable<?> tree, int budget) {
		if (budget <= 0) return -1;
		if (tree instanceof ArithmeticExpressionInfo<?> leaf) {
			if (leaf.expression().getClass() == ExprFunctionCall.class) return 1;
			Expression<?> expression = unwrap(leaf.expression());
			return CoreOptimizations.scalarLocal(expression) != null || NumericSlots.literal(expression) != null ? 1 : -1;
		}
		if (tree.getClass() != ArithmeticChain.class) return -1;
		var op = ((ArithmeticChain<?, ?, ?>) tree).skatalystOperation();
		var numeric = NumericExpression.builtin(op.operator());
		if (numeric == null) return -1;
		OperationInfo<?, ?, ?> parsed = op.operationInfo();
		if (parsed != null) {
			if (parsed.operation() != numeric) return -1;
		} else if (!tree.getReturnType().isAssignableFrom(Number.class) || !hasBuiltinPairs(op.operator())) {
			return -1;
		}
		int left = nodes(op.left(), budget - 1);
		if (left < 0) return -1;
		int right = nodes(op.right(), budget - left - 1);
		return right < 0 ? -1 : left + right + 1;
	}

	private static boolean hasBuiltinPairs(Operator operator) {
		var builtin = NumericExpression.builtin(operator);
		for (Class<?> left : BOXES) {
			for (Class<?> right : BOXES) {
				if (!NumericSlots.usesOperation(operator, left, right, builtin)) return false;
			}
		}
		return true;
	}

	@Override
	public void emit(Emitter emitter) {
		emitter.emitStatementHelper(this::emitBody);
	}

	private void emitBody(Emitter emitter) {
		MethodVisitor method = emitter.method();
		Label empty = new Label();
		Label done = new Label();
		/*
		 * Object rhs = evaluateSourceInOrder(event);
		 * if (rhs == null) { if (set) write(null); }
		 * else {
		 *     Object delta = Expression.skatalystPrepareVariableValue(rhs);
		 *     if (set) write(delta);
		 *     else changeUsing(target.getRaw(event), delta);
		 * }
		 */
		emitSource(emitter, source, empty);
		method.visitInsn(DUP);
		method.visitJumpInsn(IFNULL, empty);
		method.visitMethodInsn(INVOKESTATIC, Type.getInternalName(Expression.class), "skatalystPrepareVariableValue",
			Type.getMethodDescriptor(OBJECT, OBJECT), true);
		int delta = emitter.newLocal(OBJECT);
		method.visitVarInsn(ASTORE, delta);
		if (change == null) {
			write(emitter, delta);
		} else {
			Label original = new Label();
			emitter.loadConstant(target, Variable.class);
			emitter.loadEvent();
			method.visitMethodInsn(INVOKEVIRTUAL, VARIABLE.getInternalName(), "getRaw", Type.getMethodDescriptor(OBJECT, EVENT), false);
			int current = emitter.newLocal(OBJECT);
			method.visitVarInsn(ASTORE, current);
			emitArithmetic(emitter, change, current, delta, original);
			int result = emitter.newLocal(OBJECT);
			method.visitVarInsn(ASTORE, result);
			write(emitter, result);
			method.visitJumpInsn(GOTO, done);
			method.visitLabel(original);
			emitter.loadConstant(target, Variable.class);
			emitter.loadEvent();
			method.visitVarInsn(ALOAD, current);
			emitter.pushInt(1);
			method.visitTypeInsn(ANEWARRAY, "java/lang/Object");
			method.visitInsn(DUP);
			emitter.pushInt(0);
			method.visitVarInsn(ALOAD, delta);
			method.visitInsn(AASTORE);
			emitter.loadConstant(change == Operator.ADDITION ? ChangeMode.ADD : ChangeMode.REMOVE, ChangeMode.class);
			method.visitMethodInsn(INVOKEVIRTUAL, VARIABLE.getInternalName(), "skatalystChangeScalar",
				Type.getMethodDescriptor(Type.VOID_TYPE, EVENT, OBJECT, Type.getType(Object[].class), Type.getType(ChangeMode.class)), false);
		}
		method.visitJumpInsn(GOTO, done);
		method.visitLabel(empty);
		method.visitInsn(POP);
		if (change == null) write(emitter, -1);
		method.visitLabel(done);
		emitter.loadActualNext(effect);
	}

	private void write(Emitter emitter, int value) {
		MethodVisitor method = emitter.method();
		emitter.loadLocalName(name);
		if (value < 0) {
			method.visitInsn(ACONST_NULL);
		} else {
			method.visitVarInsn(ALOAD, value);
		}
		emitter.loadEvent();
		emitter.pushInt(1);
		method.visitMethodInsn(INVOKESTATIC, Type.getInternalName(Variables.class), "setVariable",
			Type.getMethodDescriptor(Type.VOID_TYPE, Type.getType(String.class), OBJECT, EVENT, Type.BOOLEAN_TYPE), false);
	}

	private static void emitSource(Emitter emitter, Expression<?> source, Label empty) {
		MethodVisitor method = emitter.method();
		if (source.getClass() == ConvertedExpression.class) {
			var conversion = (ConvertedExpression<?, ?>) source;
			emitSource(emitter, conversion.skatalystInput(), empty);
			method.visitInsn(DUP);
			method.visitJumpInsn(IFNULL, empty);
			emitter.loadConstant(conversion, ConvertedExpression.class);
			method.visitInsn(SWAP);
			method.visitMethodInsn(INVOKEVIRTUAL, Type.getInternalName(ConvertedExpression.class), "skatalystConvertScalar",
				Type.getMethodDescriptor(OBJECT, OBJECT), false);
		} else if (source.getClass() == ExprArithmetic.class) {
			emitTree(emitter, ((ExprArithmetic<?, ?, ?>) source).skatalystArithmetic());
		} else {
			Number literal = NumericSlots.literal(source);
			if (literal != null) {
				emitter.loadConstant(literal, Object.class);
			} else {
				emitter.loadConstant(source, Variable.class);
				emitter.loadEvent();
				method.visitMethodInsn(INVOKEVIRTUAL, VARIABLE.getInternalName(), "getSingle", Type.getMethodDescriptor(OBJECT, EVENT), false);
			}
		}
	}

	private static void emitTree(Emitter emitter, ArithmeticGettable<?> tree) {
		MethodVisitor method = emitter.method();
		if (tree instanceof ArithmeticExpressionInfo<?> leaf) {
			emitter.loadConstant(leaf, ArithmeticExpressionInfo.class);
			if (leaf.expression().getClass() == ExprFunctionCall.class) {
				// leaf.skatalystValueOrDefault(call.skatalystGetSingle(event))
				emitter.loadConstant(leaf.expression(), ExprFunctionCall.class);
				emitter.loadEvent();
				method.visitMethodInsn(INVOKEVIRTUAL, Type.getInternalName(ExprFunctionCall.class), "skatalystGetSingle",
					Type.getMethodDescriptor(OBJECT, EVENT), false);
				method.visitMethodInsn(INVOKEVIRTUAL, Type.getInternalName(ArithmeticExpressionInfo.class), "skatalystValueOrDefault",
					Type.getMethodDescriptor(OBJECT, OBJECT), false);
				return;
			}
			emitter.loadEvent();
			method.visitMethodInsn(INVOKEVIRTUAL, Type.getInternalName(ArithmeticExpressionInfo.class), "get",
				Type.getMethodDescriptor(OBJECT, EVENT), false);
			return;
		}
		var chain = (ArithmeticChain<?, ?, ?>) tree;
		var op = chain.skatalystOperation();
		Label generic = new Label();
		Label done = new Label();
		/*
		 * Object left = eval(leftNode);
		 * if (leftNode is a chain && left == null) return null;
		 * Object right = eval(rightNode);
		 * if (rightNode is a chain && right == null) return null;
		 * return numericPair(left, right) ? primitiveArithmetic(left, right) : chain.skatalystCalculate(left, right);
		 */
		int left = emitOperand(emitter, op.left(), done);
		int right = emitOperand(emitter, op.right(), done);
		emitArithmetic(emitter, op.operator(), left, right, generic);
		method.visitJumpInsn(GOTO, done);
		method.visitLabel(generic);
		emitter.loadConstant(chain, ArithmeticChain.class);
		method.visitVarInsn(ALOAD, left);
		method.visitVarInsn(ALOAD, right);
		method.visitMethodInsn(INVOKEVIRTUAL, Type.getInternalName(ArithmeticChain.class), "skatalystCalculate",
			Type.getMethodDescriptor(OBJECT, OBJECT, OBJECT), false);
		method.visitLabel(done);
	}

	private static int emitOperand(Emitter emitter, ArithmeticGettable<?> operand, Label done) {
		emitTree(emitter, operand);
		if (operand instanceof ArithmeticChain) {
			emitter.method().visitInsn(DUP);
			emitter.method().visitJumpInsn(IFNULL, done);
		}
		int slot = emitter.newLocal(OBJECT);
		emitter.method().visitVarInsn(ASTORE, slot);
		return slot;
	}

	private static void emitArithmetic(Emitter emitter, Operator op, int left, int right, Label generic) {
		/*
		 * int shape = numericShape(left, right);
		 * if (shape == 0) { ... } // Continue with the original calculation on these operands.
		 * if (shape == 1 && operator != DIVISION && integralResultFits) return boxedLong;
		 * return boxedDouble;
		 */
		MethodVisitor method = emitter.method();
		Label decimal = new Label();
		Label ready = new Label();
		// The integral branch promotes using both original boxes when the built-in overflow test fires.
		// Division always uses doubles. An unrecognized pair belongs to the caller's evaluated fallback.
		method.visitVarInsn(ALOAD, left);
		method.visitVarInsn(ALOAD, right);
		method.visitMethodInsn(INVOKESTATIC, Type.getInternalName(NumericStatementOptimization.class), "numericShape",
			Type.getMethodDescriptor(Type.INT_TYPE, OBJECT, OBJECT), false);
		if (op == Operator.DIVISION) {
			method.visitJumpInsn(IFEQ, generic);
		} else {
			Label integral = new Label();
			method.visitTableSwitchInsn(1, 2, generic, integral, decimal);
			method.visitLabel(integral);
			emitNumbers(emitter, op, INTEGRAL, left, right, decimal);
			method.visitJumpInsn(GOTO, ready);
		}
		method.visitLabel(decimal);
		emitNumbers(emitter, op, DECIMAL, left, right, generic);
		method.visitLabel(ready);
	}

	private static void emitNumbers(Emitter emitter, Operator op, NumericKind kind, int left, int right, Label overflow) {
		int a = unbox(emitter, kind, left);
		int b = unbox(emitter, kind, right);
		NumericExpression.Binary.emitOperation(emitter, op, kind, a, b, overflow);
		emitter.method().visitMethodInsn(INVOKESTATIC, Type.getInternalName(kind.boxed), "valueOf",
			Type.getMethodDescriptor(Type.getType(kind.boxed), kind.type), false);
	}

	private static int unbox(Emitter emitter, NumericKind kind, int reference) {
		MethodVisitor method = emitter.method();
		method.visitVarInsn(ALOAD, reference);
		method.visitTypeInsn(CHECKCAST, "java/lang/Number");
		method.visitMethodInsn(INVOKEVIRTUAL, "java/lang/Number", kind == INTEGRAL ? "longValue" : "doubleValue",
			Type.getMethodDescriptor(kind.type), false);
		int slot = emitter.newLocal(kind.type);
		method.visitVarInsn(kind.storeOpcode(), slot);
		return slot;
	}

	/**
	 * Runtime classes whose registered operation was verified while planning this statement.
	 */
	public static int numericShape(@Nullable Object left, @Nullable Object right) {
		boolean integralLeft = left instanceof Long || left instanceof Integer;
		boolean integralRight = right instanceof Long || right instanceof Integer;
		if (integralLeft && integralRight) return 1;
		return (integralLeft || left instanceof Double) && (integralRight || right instanceof Double) ? 2 : 0;
	}
}
