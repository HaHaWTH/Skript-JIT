package ch.njol.skript.lang.function;

import ch.njol.skript.SkriptAPIException;
import ch.njol.skript.lang.Expression;
import ch.njol.skript.lang.KeyProviderExpression;
import ch.njol.skript.lang.SkriptParser.ParseResult;
import ch.njol.skript.lang.util.SimpleExpression;
import ch.njol.skript.util.Utils;
import ch.njol.util.Kleenean;
import ch.njol.util.coll.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.bukkit.event.Event;
import org.jetbrains.annotations.ApiStatus;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.skriptlang.skript.common.function.FunctionReference;
import org.skriptlang.skript.lang.converter.Converters;

import java.lang.reflect.Array;
import java.util.Arrays;
import java.util.Collections;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.function.Predicate;

public class ExprFunctionCall<T> extends SimpleExpression<T> implements KeyProviderExpression<T> {

	private final FunctionReference<?> reference;
	private final Class<? extends T>[] returnTypes;
	private final Class<T> returnType;
	private final Map<Event, String[]> cache = Collections.synchronizedMap(new WeakHashMap<>());

	public ExprFunctionCall(FunctionReference<T> function) {
		this(function, CollectionUtils.array(function.signature().returnType()));
	}

	@SuppressWarnings("unchecked")
	public ExprFunctionCall(FunctionReference<?> reference, Class<? extends T>[] expectedReturnTypes) {
		this.reference = reference;

		Class<?> functionReturnType = reference.signature().returnType();
		Class<?> returnType = Utils.getComponentType(functionReturnType);
		if (CollectionUtils.containsSuperclass(expectedReturnTypes, returnType)) {
			// Function returns expected type already
			this.returnTypes = new Class[]{returnType};
			this.returnType = (Class<T>) returnType;
		} else {
			// Return value needs to be converted
			this.returnTypes = expectedReturnTypes;
			this.returnType = (Class<T>) Utils.getSuperType(expectedReturnTypes);
		}
	}

	@Override
	protected T @Nullable [] get(Event event) {
		Object[] values;
		Object execute = reference.execute(event);
		if (execute == null) {
			values = null;
		} else if (!execute.getClass().isArray()) {
			values = new Object[]{execute};
		} else {
			values = (Object[]) execute;
		}

		String[] keys = takeReturnKeys();
		T[] converted = convertValues(values, keys);
		cache.put(event, values == null || values.length == 0 || keys == null
			? generateNumericalKeys(converted.length) : ArrayUtils.removeAllOccurrences(keys, null));
		return converted;
	}

	/**
	 * Reads a single value for a compiled consumer which will never request this evaluation's keys.
	 */
	@ApiStatus.Internal
	public final @Nullable T skatalystGetSingle(Event event) {
		Object result = reference.execute(event);
		if (result == null || !result.getClass().isArray()) return finishScalar(result);
		// A live reference can resolve to a replacement function with a different return cardinality.
		T[] values = convertValues((Object[]) result, takeReturnKeys());
		if (values.length > 1) throw new SkriptAPIException("Call to getSingle() on a non-single expression");
		return values.length == 0 ? null : values[0];
	}

	/**
	 * Evaluates a value-only comparison, retaining the ordinary quantifier if the live result is plural.
	 */
	@ApiStatus.Internal
	public final boolean skatalystCheck(Event event, Predicate<? super T> checker, boolean negated) {
		Object result = reference.execute(event);
		if (result != null && result.getClass().isArray()) {
			return SimpleExpression.check(convertValues((Object[]) result, takeReturnKeys()), checker, negated, getAnd());
		}
		T value = finishScalar(result);
		return negated ^ (value != null && checker.test(value));
	}

	private String @Nullable [] takeReturnKeys() {
		String[] keys = reference.function().returnedKeys();
		reference.function().resetReturnValue();
		return keys;
	}

	private @Nullable T finishScalar(@Nullable Object result) {
		String[] keys = takeReturnKeys();
		if (result == null) return null;
		T value = Converters.convert(result, returnTypes);
		// Match the array conversion's treatment of a function-provided key on a failed conversion.
		if (value == null && keys != null) keys[0] = null;
		return value;
	}

	@SuppressWarnings("unchecked")
	private T[] convertValues(Object @Nullable [] values, String @Nullable [] keys) {
		T[] converted = (T[]) Array.newInstance(returnType, values == null ? 0 : values.length);
		if (converted.length == 0) return converted;
		Converters.convert(values, converted, returnTypes);
		if (keys != null) {
			for (int i = 0; i < converted.length; i++) {
				if (converted[i] == null) keys[i] = null;
			}
		}
		return ArrayUtils.removeAllOccurrences(converted, null);
	}

	@Override
	public @NotNull String @NotNull [] getArrayKeys(Event event) throws IllegalStateException {
		if (!cache.containsKey(event))
			throw new IllegalStateException();
		return cache.remove(event);
	}

	@Override
	public boolean areKeysRecommended() {
		return false;
	}

	@Override
	@SuppressWarnings("unchecked")
	public <R> @Nullable Expression<? extends R> getConvertedExpression(Class<R>... to) {
		if (CollectionUtils.containsSuperclass(to, getReturnType()))
			return (Expression<? extends R>) this;

		Class<?> returns = reference.signature().returnType();
		if (returns == null)
			return null;

		Class<?> converterType = Utils.getComponentType(returns);

		if (converterType != null && Converters.converterExists(converterType, to))
			return new ExprFunctionCall<>(reference, to);
		return null;
	}

	@Override
	public boolean isSingle() {
		return reference.isSingle();
	}

	@Override
	public Class<? extends T> getReturnType() {
		return returnType;
	}

	@Override
	public Class<? extends T>[] possibleReturnTypes() {
		return Arrays.copyOf(returnTypes, returnTypes.length);
	}

	@Override
	public boolean isLoopOf(String input) {
		return KeyProviderExpression.super.isLoopOf(input);
	}

	@Override
	public String toString(@Nullable Event event, boolean debug) {
		return reference.toString(event, debug);
	}

	@Override
	public boolean init(Expression<?>[] exprs, int matchedPattern, Kleenean isDelayed, ParseResult parseResult) {
		assert false;
		return false;
	}

	private static String[] generateNumericalKeys(int length) {
		String[] keys = new String[length];
		for (int i = 0; i < length; i++)
			keys[i] = String.valueOf(i + 1);
		return keys;
	}

}
