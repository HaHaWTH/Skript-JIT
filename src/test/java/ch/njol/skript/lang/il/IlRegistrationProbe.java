package ch.njol.skript.lang.il;

import ch.njol.skript.lang.Effect;
import ch.njol.skript.lang.Expression;
import ch.njol.skript.lang.SkriptParser;
import ch.njol.util.Kleenean;
import org.bukkit.event.Event;
import org.jetbrains.annotations.Nullable;

import java.util.List;

/** A test effect whose class file can also be defined in independent class loaders. */
public final class IlRegistrationProbe extends Effect {
	private final String registration;
	private final List<String> calls;
	private int pattern;
	private boolean tagged;

	public IlRegistrationProbe(String registration, List<String> calls) {
		this.registration = registration;
		this.calls = calls;
	}

	@Override
	public boolean init(Expression<?>[] expressions, int matchedPattern, Kleenean delayed, SkriptParser.ParseResult result) {
		pattern = matchedPattern;
		tagged = result.hasTag("tagged");
		return true;
	}

	@Override
	protected void execute(Event event) {
		calls.add(registration + "/" + pattern + "/" + tagged);
	}

	@Override
	public String toString(@Nullable Event event, boolean debug) {
		return "IL cache " + registration + " registration";
	}
}
