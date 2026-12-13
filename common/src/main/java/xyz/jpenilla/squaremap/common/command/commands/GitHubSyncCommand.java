package xyz.jpenilla.squaremap.common.command.commands;

import com.google.inject.Inject;
import org.checkerframework.checker.nullness.qual.NonNull;
import org.checkerframework.framework.qual.DefaultQualifier;
import org.incendo.cloud.context.CommandContext;
import xyz.jpenilla.squaremap.common.command.Commander;
import xyz.jpenilla.squaremap.common.command.Commands;
import xyz.jpenilla.squaremap.common.command.SquaremapCommand;
import net.kyori.adventure.text.Component;
import xyz.jpenilla.squaremap.common.render.output.GitHubTilePublisher;

import static org.incendo.cloud.minecraft.extras.RichDescription.richDescription;

/** 手动把本地残留瓦片重新推送到 GitHub。 */
@DefaultQualifier(NonNull.class)
public final class GitHubSyncCommand extends SquaremapCommand {
    @Inject
    private GitHubSyncCommand(final Commands commands) {
        super(commands);
    }

    @Override
    public void register() {
        this.commands.registerSubcommand(builder ->
            builder.literal("githubsync")
                .commandDescription(richDescription(Component.text("重新扫描并上传本地瓦片")))
                .permission("squaremap.command.githubsync")
                .handler(this::execute));
    }

    private void execute(final CommandContext<Commander> context) {
        final Commander sender = context.sender();
        for (final String line : GitHubTilePublisher.manualSync().split("\n")) {
            sender.sendMessage(Component.text(line));
        }
    }
}