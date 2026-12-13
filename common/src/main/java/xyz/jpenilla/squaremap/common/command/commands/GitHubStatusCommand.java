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

/** 显示 GitHub 瓦片发布器的状态。 */
@DefaultQualifier(NonNull.class)
public final class GitHubStatusCommand extends SquaremapCommand {
    @Inject
    private GitHubStatusCommand(final Commands commands) {
        super(commands);
    }

    @Override
    public void register() {
        this.commands.registerSubcommand(builder ->
            builder.literal("githubstatus")
                .commandDescription(richDescription(Component.text("GitHub 瓦片发布状态")))
                .permission("squaremap.command.githubstatus")
                .handler(this::execute));
    }

    private void execute(final CommandContext<Commander> context) {
        final Commander sender = context.sender();
        for (final String line : GitHubTilePublisher.describeStatus().split("\\n")) {
            sender.sendMessage(Component.text(line));
        }
    }
}