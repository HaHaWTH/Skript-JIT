package org.skriptlang.skript.common.function;

import ch.njol.skript.lang.Expression;
import ch.njol.skript.registrations.Classes;
import org.bukkit.event.Event;
import org.jetbrains.annotations.Nullable;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Prepared single-valued arguments in evaluation order, with names available to the normal entry on a miss.
 */
record PositionalFunctionArguments(Layout layout, @Nullable Object first, @Nullable Object second,
		@Nullable Object third, @Nullable Object fourth) implements FunctionArguments {

	@Override
	public <T> T get(String name) {
		return value(layout.position(Objects.requireNonNull(name, "name cannot be null")));
	}

	@Override
	public <T> T getOrDefault(String name, T defaultValue) {
		int index = layout.position(Objects.requireNonNull(name, "name cannot be null"));
		return index < 0 ? defaultValue : value(index);
	}

	@Override
	public <T> T getOrDefault(String name, Supplier<T> defaultValue) {
		T value = value(layout.position(Objects.requireNonNull(name, "name cannot be null")));
		return value == null ? defaultValue.get() : value;
	}

	@Override
	public Set<String> names() {
		return layout.nameSet;
	}

	@SuppressWarnings("unchecked")
	private <T> T value(int index) {
		return (T) switch (index) {
			case 0 -> first;
			case 1 -> second;
			case 2 -> third;
			case 3 -> fourth;
			default -> null;
		};
	}

	static final class Layout {
		private final List<String> names;
		private final Set<String> nameSet;
		private final List<Expression<?>> expressions;

		Layout(List<String> names, List<Expression<?>> expressions) {
			this.names = List.copyOf(names);
			this.nameSet = Collections.unmodifiableSet(new LinkedHashSet<>(names));
			this.expressions = List.copyOf(expressions);
		}

		PositionalFunctionArguments evaluate(Event event) {
			return new PositionalFunctionArguments(this, evaluate(0, event), evaluate(1, event),
				evaluate(2, event), evaluate(3, event));
		}

		private @Nullable Object evaluate(int index, Event event) {
			return index < expressions.size() ? Classes.clone(expressions.get(index).getSingle(event)) : null;
		}

		private int position(String name) {
			for (int index = 0; index < names.size(); index++) {
				if (names.get(index).equals(name)) return index;
			}
			return -1;
		}
	}
}
