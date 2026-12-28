package net.minecraft.world.entity;

// Test fixture for the Minecraft handle expected by Folia's entity scheduler.
public final class Entity {
    public volatile Thread owner;
    public boolean isRemoved() { return owner == null; }
}
