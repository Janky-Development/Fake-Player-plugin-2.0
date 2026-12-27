package me.bill.fakePlayerPlugin.command;

import java.util.List;
import java.util.Locale;

import org.bukkit.command.CommandSender;

import me.bill.fakePlayerPlugin.FakePlayerPlugin;
import me.bill.fakePlayerPlugin.lang.Lang;
import me.bill.fakePlayerPlugin.permission.Perm;
import me.bill.fakePlayerPlugin.util.UpdateChecker;

/** {@code /fpp update} checks Modrinth now; {@code /fpp update install} also downloads the update. */
public final class UpdateCommand implements FppCommand {
    private final FakePlayerPlugin plugin;

    public UpdateCommand(FakePlayerPlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String getName() {
        return "update";
    }

    @Override
    public String getUsage() {
        return "[install]";
    }

    @Override
    public String getDescription() {
        return "Check Modrinth for a new version, or download it for the next restart.";
    }

    @Override
    public String getPermission() {
        return Perm.UPDATE;
    }

    @Override
    public boolean canUse(CommandSender sender) {
        return Perm.has(sender, Perm.UPDATE);
    }

    @Override
    public boolean execute(CommandSender sender, String[] args) {
        boolean install = args.length == 1 && args[0].equalsIgnoreCase("install");
        if (args.length > 0 && !install) {
            sender.sendMessage(Lang.get("update-usage"));
            return true;
        }
        sender.sendMessage(Lang.get("update-checking"));
        UpdateChecker.check(plugin, sender, install);
        return true;
    }

    @Override
    public List<String> tabComplete(CommandSender sender, String[] args) {
        return args.length == 1 && "install".startsWith(args[0].toLowerCase(Locale.ROOT))
                ? List.of("install")
                : List.of();
    }
}
