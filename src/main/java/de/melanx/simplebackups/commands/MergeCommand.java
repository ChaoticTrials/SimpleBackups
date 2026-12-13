package de.melanx.simplebackups.commands;

import com.mojang.brigadier.Command;
import com.mojang.brigadier.builder.ArgumentBuilder;
import com.mojang.brigadier.context.CommandContext;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import com.mojang.brigadier.exceptions.SimpleCommandExceptionType;
import de.melanx.simplebackups.BackupChain;
import de.melanx.simplebackups.BackupChainManager;
import de.melanx.simplebackups.merging.MergerBase;
import de.melanx.simplebackups.merging.SbkMerger;
import de.melanx.simplebackups.merging.ZipMerger;
import de.melanx.simplebackups.merging.ZstdMerger;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.commands.suggestions.SuggestionContext;
import net.minecraft.commands.suggestions.SuggestionProviders;
import net.minecraft.network.chat.Component;

public class MergeCommand implements Command<CommandSourceStack> {

    public static ArgumentBuilder<CommandSourceStack, ?> register() {
        return Commands.literal("mergeBackups")
                .then(Commands.argument("chain", StringArgument.string()).suggests(
                                SuggestionProviders.serverOnly((server, _, builder) -> {
                                    String levelId = server.storageSource.getLevelId();
                                    BackupChainManager manager = BackupChainManager.get(levelId);

                                    return SuggestionContext.suggest(manager.getChains().stream().map(chain -> chain.getParentFolder().getFileName().toString()), builder);
                                })
                        )
                        .executes(new MergeCommand()));
    }

    @Override
    public int run(CommandContext<CommandSourceStack> commandContext) throws CommandSyntaxException {
        String chainName = StringArgument.getString(commandContext, "chain");
        BackupChainManager manager = BackupChainManager.get(commandContext.getSource().getServer().storageSource.getLevelId());

        for (BackupChain chain : manager.getChains()) {
            if (chain.getParentFolder().getFileName().toString().equals(chainName)) {
                MergerBase base = switch(chain.getFormat()) {
                    case ZIP -> new ZipMerger(chain, commandContext);
                    case ZSTD -> new ZstdMerger(chain, commandContext);
                    case SBK -> new SbkMerger(chain, commandContext);
                };

                // checks the chain's type and that no other merge is running, then merges in the background
                base.merge();
                return 1;
            }
        }

        throw new SimpleCommandExceptionType(Component.translatable("simplebackups.commands.no_such_chain", chainName)).create();
    }
}
