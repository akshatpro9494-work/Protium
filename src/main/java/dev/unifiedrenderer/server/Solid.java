package dev.unifiedrenderer.server;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.level.entity.EntityAccess;
import net.minecraft.world.level.entity.EntitySectionStorage;

/** Almost no creature stands in the way of another like a block does; only boats, shulkers and happy ghasts can. Known by class, so that nobody has to be asked. */
public final class Solid {
    public interface Section { boolean unifiedRenderer$hasSolid(); }

    public interface Sections { EntitySectionStorage<?> unifiedRenderer$sections(); }

    private static final ClassValue<Boolean> CAN_BLOCK = overrides("canBeCollidedWith"), CHOOSES = overrides("canCollideWith");

    private Solid() {}

    /** Whether others may bump into it. */
    public static boolean canBlock(EntityAccess creature) { return CAN_BLOCK.get(creature.getClass()); }

    /** Whether it has its own opinion on what it bumps into. */
    public static boolean chooses(Entity creature) { return CHOOSES.get(creature.getClass()); }

    private static ClassValue<Boolean> overrides(String method) {
        return new ClassValue<>() {
            @Override protected Boolean computeValue(Class<?> type) {
                try {
                    return type.getMethod(method, Entity.class).getDeclaringClass() != Entity.class;
                } catch (ReflectiveOperationException | LinkageError unknown) {
                    return true;
                }
            }
        };
    }
}
