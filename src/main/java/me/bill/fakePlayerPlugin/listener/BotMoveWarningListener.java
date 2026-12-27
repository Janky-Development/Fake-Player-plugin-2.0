package me.bill.fakePlayerPlugin.listener;

import io.papermc.paper.event.player.PlayerFailMoveEvent;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;

import me.bill.fakePlayerPlugin.fakeplayer.FakePlayerManager;

public final class BotMoveWarningListener implements Listener {

    private final FakePlayerManager manager;

    public BotMoveWarningListener(FakePlayerManager manager) {
        this.manager = manager;
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onFailedMove(PlayerFailMoveEvent event) {
        if (event.getFailReason() != PlayerFailMoveEvent.FailReason.MOVED_TOO_QUICKLY) return;
        if (manager.getByUuid(event.getPlayer().getUniqueId()) == null) return;
        event.setLogWarning(false);
    }
}
