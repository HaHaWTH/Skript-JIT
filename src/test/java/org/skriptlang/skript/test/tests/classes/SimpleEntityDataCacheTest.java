package org.skriptlang.skript.test.tests.classes;

import ch.njol.skript.test.runner.SkriptJUnitTest;
import org.bukkit.entity.CaveSpider;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Monster;
import org.bukkit.entity.Spider;
import org.junit.Test;
import org.skriptlang.skript.bukkit.entity.EntityData;
import org.skriptlang.skript.bukkit.entity.data.SimpleEntityData;

import java.lang.reflect.Proxy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class SimpleEntityDataCacheTest extends SkriptJUnitTest {

	@Test
	public void resolvesConcreteTypesAndKeepsSupertypeMatching() {
		Spider spider = getTestWorld().spawn(getTestLocation(), Spider.class);
		try {
			CaveSpider caveSpider = getTestWorld().spawn(getTestLocation(), CaveSpider.class);
			try {
				SimpleEntityData spiderType = new SimpleEntityData(Spider.class);
				SimpleEntityData caveSpiderType = new SimpleEntityData(CaveSpider.class);
				SimpleEntityData monsterType = new SimpleEntityData(Monster.class);
				for (int pass = 0; pass < 2; pass++) {
					assertEquals(spiderType, new SimpleEntityData(spider));
					assertEquals(caveSpiderType, new SimpleEntityData(caveSpider));
					assertTrue(spiderType.isInstance(spider));
					assertFalse(spiderType.isInstance(caveSpider));
					assertTrue(caveSpiderType.isInstance(caveSpider));
					assertTrue(monsterType.isInstance(spider));
					assertTrue(monsterType.isInstance(caveSpider));
				}
			} finally {
				caveSpider.remove();
			}
		} finally {
			spider.remove();
		}
	}

	@Test
	public void lateRegistrationChangesTheClosestClassAfterItWasLookedUp() {
		// A test-only interface keeps this extra registration separate from real Bukkit entity types.
		Entity probe = (Entity) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { LateBoundSpider.class },
			(proxy, method, arguments) -> { throw new AssertionError("Unexpected entity method: " + method.getName()); });
		SimpleEntityData spiderType = new SimpleEntityData(Spider.class);
		assertEquals(Spider.class, new SimpleEntityData(probe).getType());
		assertEquals(spiderType, EntityData.fromClass(LateBoundSpider.class));
		assertEquals(spiderType, EntityData.fromEntity(probe));
		assertTrue(spiderType.isInstance(probe));

		SimpleEntityData.SimpleEntityBuilder.buildSimple(LateBoundSpider.class, "cache probe spider:s @a", "cache probe spider[plural:s]");

		assertEquals(LateBoundSpider.class, new SimpleEntityData(probe).getType());
		assertFalse(spiderType.isInstance(probe));
		SimpleEntityData registeredType = new SimpleEntityData(LateBoundSpider.class);
		assertTrue(registeredType.isInstance(probe));
		assertEquals(registeredType, EntityData.fromClass(LateBoundSpider.class));
		assertEquals(registeredType, EntityData.fromEntity(probe));
	}

	public interface LateBoundSpider extends Spider { }

}
