package io.gunmu.skatalyst.compiler.debug;

import ch.njol.skript.config.Config;
import ch.njol.skript.lang.Trigger;
import ch.njol.skript.lang.util.SimpleEvent;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.skriptlang.skript.lang.script.Script;

import java.io.IOException;
import java.lang.invoke.MethodHandles;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractList;
import java.util.List;
import java.util.stream.Stream;

import static java.nio.file.LinkOption.NOFOLLOW_LINKS;
import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeNoException;

public class ClassExporterTest {

	@Rule
	public final TemporaryFolder temporary = new TemporaryFolder();

	@Test
	public void disabledExporterLeavesExistingFilesUntouched() throws IOException {
		Path directory = temporary.newFolder("export").toPath();
		Path marker = Files.writeString(directory.resolve("existing.class"), "preserve");
		var exporter = new ClassExporter(directory, false);

		assertEquals(ClassExporter.DISABLED, exporter.currentGeneration());
		assertNull(exporter.open(trigger(), exporter.currentGeneration()));
		exporter.resetExports();
		assertEquals("preserve", Files.readString(marker));
	}

	@Test
	public void exportPairsClassBytesWithIndexedDataAndDoesNotCallAddonToString() throws IOException {
		Path root = temporary.getRoot().toPath().resolve(".skatalyst.out");
		var exporter = new ClassExporter(root, true);
		var child = trigger();
		var trigger = new Trigger(null, "test\ntrigger", new SimpleEvent(), List.of(child));
		var compilation = exporter.open(trigger, exporter.currentGeneration());
		assertNotNull(compilation);
		byte[] firstClass = {0x12, 0x34};
		byte[] secondClass = {0x56};
		byte[] scalarClass = {0x78};
		var customNumber = new UnprintableNumber();
		var customList = new UnprintableList();
		var smallList = List.of("second");
		var nestedList = List.of("names", customList, smallList);
		var listWithNull = Stream.of(1, null, 3).toList();
		var handle = MethodHandles.identity(String.class);
		compilation.write(firstClass, List.of("line\n\"two\"", 42L, UnprintableEnum.VALUE, child, handle, customNumber,
			nestedList, customList, listWithNull), false);
		compilation.write(scalarClass, List.of("scalar"), true);
		compilation.write(secondClass, List.of(smallList), false);

		Path directory = onlyCompilation(root);
		assertArrayEquals(firstClass, Files.readAllBytes(directory.resolve("chunk-00.class")));
		assertArrayEquals(secondClass, Files.readAllBytes(directory.resolve("chunk-01.class")));
		assertArrayEquals(scalarClass, Files.readAllBytes(directory.resolve("scalar-function.class")));
		assertEquals(List.of(
			"Trigger \"test\\ntrigger\"",
			"Class data (index -> type and value)",
			"0 -> java.lang.String = \"line\\n\\\"two\\\"\"",
			"1 -> java.lang.Long = 42",
			"2 -> " + UnprintableEnum.class.getName() + " = VALUE",
			"3 -> ch.njol.skript.lang.Trigger @ trigger[0]",
			"4 -> " + handle.getClass().getName() + " = (Ljava/lang/String;)Ljava/lang/String;",
			"5 -> " + UnprintableNumber.class.getName(),
			"6 -> " + nestedList.getClass().getName() + " = [\"names\", <" + UnprintableList.class.getName()
				+ ">, <" + smallList.getClass().getName() + ">]",
			"7 -> " + UnprintableList.class.getName(),
			"8 -> " + listWithNull.getClass().getName() + " = [1, null, 3]"
		), Files.readAllLines(directory.resolve("chunk-00.class-data.txt")));
		assertTrue(Files.readString(directory.resolve("chunk-01.class-data.txt"))
			.contains("0 -> " + smallList.getClass().getName() + " = [\"second\"]"));
		assertTrue(Files.readString(directory.resolve("scalar-function.class-data.txt")).contains("0 -> java.lang.String = \"scalar\""));
	}

	@Test
	public void exportDoesNotCallAddonTriggerMetadataGetters() throws IOException {
		Path root = temporary.getRoot().toPath().resolve(".skatalyst.out");
		var exporter = new ClassExporter(root, true);
		var trigger = new Trigger(null, "addon", new SimpleEvent(), List.of()) {
			@Override
			public String getName() {
				throw new IllegalStateException("Addon trigger requires the server thread");
			}
		};
		var compilation = exporter.open(trigger, exporter.currentGeneration());
		assertNotNull(compilation);
		compilation.write(new byte[]{1}, List.of(), false);
		assertTrue(Files.readString(onlyCompilation(root).resolve("chunk-00.class-data.txt"))
			.startsWith("Trigger <" + trigger.getClass().getName() + ">\n"));
	}

	@Test
	public void exportSupportsUnnamedScriptMetadata() throws IOException {
		Path root = temporary.getRoot().toPath().resolve(".skatalyst.out");
		var exporter = new ClassExporter(root, true);
		var script = new Script(new Config(null, null), List.of());
		var trigger = new Trigger(script, "anonymous script trigger", new SimpleEvent(), List.of());
		var compilation = exporter.open(trigger, exporter.currentGeneration());
		assertNotNull(compilation);
		compilation.write(new byte[]{1}, List.of(), false);
		assertEquals(List.of("Trigger \"anonymous script trigger\"", "Class data (index -> type and value)"),
			Files.readAllLines(onlyCompilation(root).resolve("chunk-00.class-data.txt")));
	}

	@Test
	public void resetClearsOldOutputAndRejectsStaleCompilationWrites() throws IOException {
		Path root = temporary.getRoot().toPath().resolve(".skatalyst.out");
		var exporter = new ClassExporter(root, true);
		var trigger = trigger();
		long firstGeneration = exporter.currentGeneration();
		var stale = exporter.open(trigger, firstGeneration);
		assertNotNull(stale);
		stale.write(new byte[]{1}, List.of(), false);
		assertTrue(Files.exists(onlyCompilation(root).resolve("chunk-00.class")));

		exporter.resetExports();
		assertFalse(Files.exists(root));
		assertNull(exporter.open(trigger, firstGeneration));
		stale.write(new byte[]{2}, List.of(), false);
		assertFalse(Files.exists(root));

		var current = exporter.open(trigger, exporter.currentGeneration());
		assertNotNull(current);
		current.write(new byte[]{3}, List.of(), false);
		stale.write(new byte[]{4}, List.of(), true);
		Path directory = onlyCompilation(root);
		assertArrayEquals(new byte[]{3}, Files.readAllBytes(directory.resolve("chunk-00.class")));
		assertFalse(Files.exists(directory.resolve("scalar-function.class")));
	}

	@Test
	public void resetRemovesDirectoryLinkWithoutTouchingItsTarget() throws IOException {
		Path root = temporary.newFolder("export").toPath();
		Path outside = temporary.newFolder("outside").toPath();
		Path marker = Files.writeString(outside.resolve("keep.txt"), "preserve");
		Path link = root.resolve("linked-output");
		try {
			Files.createSymbolicLink(link, outside);
		} catch (IOException | UnsupportedOperationException failure) {
			assumeNoException("Directory symbolic links unavailable", failure);
		}
		var exporter = new ClassExporter(root, true);
		exporter.resetExports();

		assertFalse(Files.exists(root, NOFOLLOW_LINKS));
		assertEquals("preserve", Files.readString(marker));
	}

	private static Path onlyCompilation(Path root) throws IOException {
		try (var contents = Files.list(root)) {
			List<Path> entries = contents.toList();
			assertEquals(1, entries.size());
			return entries.getFirst();
		}
	}

	private static Trigger trigger() {
		return new Trigger(null, "test trigger", new SimpleEvent(), List.of());
	}

	private enum UnprintableEnum {
		VALUE;

		@Override
		public String toString() {
			throw new AssertionError("Addon enum must be identified by name()");
		}
	}

	private static final class UnprintableNumber extends Number {

		@Override
		public int intValue() {
			throw new AssertionError("Unsupported number must be identified by type");
		}

		@Override
		public long longValue() {
			throw new AssertionError("Unsupported number must be identified by type");
		}

		@Override
		public float floatValue() {
			throw new AssertionError("Unsupported number must be identified by type");
		}

		@Override
		public double doubleValue() {
			throw new AssertionError("Unsupported number must be identified by type");
		}

		@Override
		public String toString() {
			throw new AssertionError("Unsupported number must be identified by type");
		}
	}

	private static final class UnprintableList extends AbstractList<Object> {
		@Override
		public Object get(int index) {
			throw new AssertionError("Addon list contents must not be inspected");
		}

		@Override
		public int size() {
			throw new AssertionError("Addon list size must not be inspected");
		}
	}

}
