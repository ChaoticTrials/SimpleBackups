package de.melanx.simplebackups.commands;

import com.mojang.serialization.MapCodec;
import de.melanx.simplebackups.config.SyncedConfig;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionSet;
import net.minecraft.server.permissions.Permissions;

import javax.annotation.Nonnull;

public class CommandPermission implements PermissionCheck {

    public static final CommandPermission INSTANCE = new CommandPermission();
    private static final MapCodec<CommandPermission> MAP_CODEC = MapCodec.unit(INSTANCE);

    private CommandPermission() {}

    @Override
    public boolean check(@Nonnull PermissionSet source) {
        return SyncedConfig.commandsCheatsDisabled() || source.hasPermission(Permissions.COMMANDS_GAMEMASTER);
    }

    @Nonnull
    @Override
    public MapCodec<CommandPermission> codec() {
        return MAP_CODEC;
    }
}
