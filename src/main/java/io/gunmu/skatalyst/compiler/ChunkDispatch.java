package io.gunmu.skatalyst.compiler;

import ch.njol.skript.lang.TriggerItem;
import io.gunmu.skatalyst.compiler.BytecodeCompiler.Emitter;
import io.gunmu.skatalyst.compiler.ChunkLayout.Item;
import org.jetbrains.annotations.Nullable;
import org.objectweb.asm.Label;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static io.gunmu.skatalyst.compiler.BytecodeCompiler.NEXT;
import static org.objectweb.asm.Opcodes.*;

final class ChunkDispatch {

	final Label[] labels;
	private final Emitter emitter;
	private final List<Item> items;
	private final Map<TriggerItem, Integer> indices;
	private final List<Integer> targets = new ArrayList<>(5);
	private final Map<List<Integer>, Label> coldExits = new LinkedHashMap<>();

	ChunkDispatch(Emitter emitter, List<Item> items) {
		this.emitter = emitter;
		this.items = items;
		labels = new Label[items.size()];
		indices = new IdentityHashMap<>(items.size());
		for (int index = 0; index < items.size(); index++) {
			labels[index] = new Label();
			indices.put(items.get(index).node(), index);
		}
	}

	void fixedExit(@Nullable TriggerItem successor) {
		Integer index = indices.get(successor);
		if (index != null) {
			emitter.method().visitJumpInsn(GOTO, labels[index]);
			return;
		}
		if (successor == null) {
			emitter.method().visitInsn(ACONST_NULL);
		} else {
			emitter.loadConstant(successor, TriggerItem.class);
		}
		emitter.method().visitInsn(ARETURN);
	}

	void dynamicExit(Item item, @Nullable TriggerItem adjacent, @Nullable TriggerItem regionTail) {
		Integer tail = regionTail == null ? null : indices.get(regionTail);
		TriggerItem regionExit = tail == null ? null : items.get(tail).following();
		TriggerItem fallthrough = adjacent != null && (item.expects(adjacent) || adjacent == regionExit) ? adjacent : null;
		targets.clear();
		addTarget(item.firstChild(), fallthrough);
		addTarget(item.following(), fallthrough);
		addTarget(item.exit(), fallthrough);
		addTarget(item.ancestorExit(), fallthrough);
		addTarget(regionExit, fallthrough);

		/*
		 * TriggerItem next = <the cursor returned by this case>;
		 * if (next != adjacent) goto coldExit;
		 * // Fall through to the next case on a match.
		 */
		var method = emitter.method();
		method.visitVarInsn(ASTORE, NEXT);
		if (fallthrough == null) {
			emitTargets(targets);
			return;
		}
		Label cold = coldExits.get(targets);
		if (cold == null) {
			cold = new Label();
			coldExits.put(List.copyOf(targets), cold);
		}
		method.visitVarInsn(ALOAD, NEXT);
		emitter.loadConstant(fallthrough, TriggerItem.class);
		method.visitJumpInsn(IF_ACMPNE, cold);
	}

	private void addTarget(@Nullable TriggerItem target, @Nullable TriggerItem fallthrough) {
		if (target == null || target == fallthrough) return;
		Integer index = indices.get(target);
		if (index != null && !targets.contains(index)) targets.add(index);
	}

	void emitColdExits() {
		for (var exit : coldExits.entrySet()) {
			emitter.method().visitLabel(exit.getValue());
			emitTargets(exit.getKey());
		}
	}

	private void emitTargets(List<Integer> indices) {
		/*
		 * if (next == firstTarget) goto firstCase;
		 * if (next == secondTarget) goto secondCase;
		 * ...
		 * return next;
		 */
		var method = emitter.method();
		for (int index : indices) {
			method.visitVarInsn(ALOAD, NEXT);
			emitter.loadConstant(items.get(index).node(), TriggerItem.class);
			method.visitJumpInsn(IF_ACMPEQ, labels[index]);
		}
		method.visitVarInsn(ALOAD, NEXT);
		method.visitInsn(ARETURN);
	}
}
