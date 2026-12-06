package ch.njol.skript.expressions.arithmetic;

import org.bukkit.event.Event;

import ch.njol.skript.lang.Expression;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.Nullable;
import org.skriptlang.skript.lang.arithmetic.Arithmetics;

/**
 * Arithmetic gettable wrapped around an expression.
 *
 * @param <T> expression type
 */
public record ArithmeticExpressionInfo<T>(Expression<? extends T> expression) implements ArithmeticGettable<T> {

	@Override
	public @Nullable T get(Event event) {
		return skatalystValueOrDefault(expression.getSingle(event));
	}

	/** Applies the arithmetic default to an operand that has already been evaluated once. */
	@ApiStatus.Internal
	public @Nullable T skatalystValueOrDefault(@Nullable T value) {
		return value == null ? Arithmetics.getDefaultValue(expression.getReturnType()) : value;
	}

	@Override
	public Class<? extends T> getReturnType() {
		return expression.getReturnType();
	}

}
