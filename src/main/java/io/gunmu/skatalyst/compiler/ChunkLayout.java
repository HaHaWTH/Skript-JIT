package io.gunmu.skatalyst.compiler;

import ch.njol.skript.lang.TriggerItem;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Label;

import java.util.List;

final class ChunkLayout {

	private static final int MAX_ITEMS = 64;

	private ChunkLayout() {
	}

	record Item(TriggerItem node, @Nullable TriggerItem firstChild, @Nullable TriggerItem following,
				@Nullable TriggerItem exit, @Nullable TriggerItem ancestorExit, int loopItems) {
		boolean expects(TriggerItem item) {
			return item == firstChild || item == following || item == exit || item == ancestorExit;
		}
	}

	static int nextEnd(List<Item> items, int start) {
		int end = start + Math.min(MAX_ITEMS, items.size() - start);
		if (end == items.size()) return end;
		for (int index = start; index < end; index++) {
			int loopItems = items.get(index).loopItems();
			if (loopItems <= MAX_ITEMS && loopItems > end - index) return index;
		}
		return end;
	}

	/**
	 * Finds a cut near the midpoint of the case bodies emitted so far
	 */
	static int split(List<Item> items, Label[] entries, int emitted, int endOffset) {
		int first = entries[0].getOffset();
		int middle = first + (endOffset - first) / 2;
		int best = 0;
		int closest = Integer.MAX_VALUE;
		for (int index = 0; index < items.size(); ) {
			int loopItems = items.get(index).loopItems();
			// The enclosing loop itself may exceed the budget, but nested loops can still fit.
			if (loopItems > 1 && loopItems < items.size() && loopItems <= items.size() - index) {
				index += loopItems;
			} else {
				index++;
			}
			if (index == items.size()) break;
			// A loop starting at entry zero can extend beyond the measured prefix.
			// Try it by itself before considering any cuts inside it.
			if (index >= emitted) return best == 0 ? index : best;
			int distance = Math.abs(entries[index].getOffset() - middle);
			if (distance < closest) {
				closest = distance;
				best = index;
			}
		}
		return best;
	}
}
