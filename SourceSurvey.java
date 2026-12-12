package me.server.survey;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class SourceSurvey extends JavaPlugin implements Listener {
    private static final String[] ANSWERS = {"От друга", "Мониторинг серверов", "YouTube", "TikTok", "Discord / Telegram", "Другое"};
    private static final Material[] ICONS = {Material.PLAYER_HEAD, Material.COMPASS, Material.REDSTONE_BLOCK,
            Material.NOTE_BLOCK, Material.WRITABLE_BOOK, Material.OAK_SIGN};

    private final Set<UUID> typing = ConcurrentHashMap.newKeySet();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private File file;
    private YamlConfiguration data;

    private static final class Menu implements InventoryHolder {
        private Inventory inventory;
        @Override public Inventory getInventory() { return inventory; }
    }

    @Override
    public void onEnable() {
        getDataFolder().mkdirs();
        file = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(file);
        getServer().getPluginManager().registerEvents(this, this);
    }

    private void save() {
        try { data.save(file); }
        catch (IOException e) { getLogger().warning("Не удалось сохранить data.yml: " + e.getMessage()); }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player p = event.getPlayer();
        String path = p.getUniqueId().toString();
        InetSocketAddress host = p.getVirtualHost();
        data.set(path + ".name", p.getName());
        if (!data.contains(path + ".address") && host != null) {
            data.set(path + ".address", host.getHostString());
        }
        save();
        if (!data.contains(path + ".city")) locate(p, path);
        if (!data.contains(path + ".firstJoin")) {
            data.set(path + ".firstJoin", new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm")
                    .format(new Date(p.getFirstPlayed())));
            save();
        }
        // клиент присылает свои настройки чуть позже входа
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (!p.isOnline()) return;
            data.set(path + ".client", p.getClientBrandName());
            data.set(path + ".language", p.locale().toLanguageTag());
            data.set(path + ".protocol", p.getProtocolVersion());
            data.set(path + ".viewDistance", p.getClientViewDistance());
            data.set(path + ".ping", p.getPing());
            data.set(path + ".minutes", p.getStatistic(org.bukkit.Statistic.PLAY_ONE_MINUTE) / 1200);
            save();
        }, 100L);
        if (!data.contains(path + ".answer")) {
            // повторяем: плагин авторизации или лобби может закрыть первое меню
            int[] attempts = {0};
            Bukkit.getScheduler().runTaskTimer(this, task -> {
                if (!p.isOnline() || data.contains(path + ".answer") || attempts[0] >= 8) {
                    task.cancel();
                    return;
                }
                if (typing.contains(p.getUniqueId())) return;
                var type = p.getOpenInventory().getTopInventory().getType();
                if (type != org.bukkit.event.inventory.InventoryType.CRAFTING
                        && type != org.bukkit.event.inventory.InventoryType.CREATIVE) return;
                attempts[0]++;
                openMenu(p);
            }, 100L, 300L);
        }
    }

    private void locate(Player p, String path) {
        InetSocketAddress socket = p.getAddress();
        if (socket == null || socket.getAddress() == null) return;
        InetAddress ip = socket.getAddress();
        if (ip.isLoopbackAddress() || ip.isSiteLocalAddress()) return;
        p.sendMessage(Component.text("Для статистики сервер определяет ваш город по IP через ip-api.com.",
                NamedTextColor.GRAY));
        HttpRequest request = HttpRequest.newBuilder(URI.create(
                "http://ip-api.com/json/" + ip.getHostAddress() + "?fields=status,country,city&lang=ru"))
                .timeout(Duration.ofSeconds(5)).build();
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenAccept(response -> {
            if (response.statusCode() != 200) return;
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            if (!"success".equals(json.get("status").getAsString())) return;
            String country = json.get("country").getAsString();
            String city = json.get("city").getAsString();
            Bukkit.getScheduler().runTask(this, () -> {
                data.set(path + ".country", country);
                data.set(path + ".city", city);
                save();
            });
        }).exceptionally(error -> {
            getLogger().warning("Не удалось определить город: " + error.getClass().getSimpleName());
            return null;
        });
    }

    private void openMenu(Player p) {
        Menu menu = new Menu();
        menu.inventory = Bukkit.createInventory(menu, 9, Component.text("Откуда вы узнали о нас?"));
        for (int i = 0; i < ANSWERS.length; i++) {
            ItemStack item = new ItemStack(ICONS[i]);
            String title = ANSWERS[i];
            item.editMeta(meta -> meta.displayName(Component.text(title, NamedTextColor.YELLOW)));
            menu.inventory.setItem(i, item);
        }
        p.openInventory(menu.inventory);
    }

    @EventHandler
    public void onClick(InventoryClickEvent event) {
        if (!(event.getInventory().getHolder() instanceof Menu)) return;
        event.setCancelled(true);
        int slot = event.getRawSlot();
        if (slot < 0 || slot >= ANSWERS.length) return;
        Player p = (Player) event.getWhoClicked();
        Bukkit.getScheduler().runTask(this, () -> p.closeInventory());
        if (slot == ANSWERS.length - 1) {
            typing.add(p.getUniqueId());
            p.sendMessage(Component.text("Напишите в чат, откуда узнали о сервере:", NamedTextColor.AQUA));
        } else {
            answer(p, ANSWERS[slot]);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent event) {
        if (event.getInventory().getHolder() instanceof Menu) event.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncChatEvent event) {
        Player p = event.getPlayer();
        if (!typing.remove(p.getUniqueId())) return;
        event.setCancelled(true);
        String text = PlainTextComponentSerializer.plainText().serialize(event.message());
        String shortText = text.substring(0, Math.min(text.length(), 100));
        Bukkit.getScheduler().runTask(this, () -> answer(p, "Другое: " + shortText));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        typing.remove(event.getPlayer().getUniqueId());
    }

    private void answer(Player p, String text) {
        data.set(p.getUniqueId() + ".answer", text);
        save();
        p.sendMessage(Component.text("Спасибо за ответ!", NamedTextColor.GREEN));
        Bukkit.broadcast(Component.text(p.getName() + " узнал о сервере: " + text, NamedTextColor.GRAY),
                "sourcesurvey.admin");
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        Map<String, Integer> stats = new TreeMap<>();
        for (String id : data.getKeys(false)) {
            String name = data.getString(id + ".name", "?");
            String answer = data.getString(id + ".answer", "не ответил");
            if (args.length > 0) {
                if (name.equalsIgnoreCase(args[0])) {
                    sender.sendMessage("--- SourceSurvey v3: " + name + " ---");
                    sender.sendMessage("Первый вход: " + data.getString(id + ".firstJoin", "?")
                            + ", наиграно минут (на момент входа): " + data.getInt(id + ".minutes"));
                    sender.sendMessage("Клиент: " + data.getString(id + ".client", "?")
                            + ", язык: " + data.getString(id + ".language", "?")
                            + ", протокол: " + data.getInt(id + ".protocol"));
                    sender.sendMessage("Пинг: " + data.getInt(id + ".ping")
                            + " мс, прорисовка: " + data.getInt(id + ".viewDistance"));
                    sender.sendMessage("Страна: " + data.getString(id + ".country", "неизвестна")
                            + ", город: " + data.getString(id + ".city", "неизвестен"));
                    sender.sendMessage(name + ": " + answer + ", адрес входа: "
                            + data.getString(id + ".address", "неизвестен"));
                    return true;
                }
            } else {
                String city = data.getString(id + ".city", "");
                if (!city.isEmpty()) stats.merge("Город " + city, 1, Integer::sum);
                stats.merge(answer.startsWith("Другое") ? "Другое" : answer, 1, Integer::sum);
            }
        }
        if (args.length > 0) sender.sendMessage("Игрок не найден.");
        else if (stats.isEmpty()) sender.sendMessage("Данных пока нет.");
        else stats.forEach((k, v) -> sender.sendMessage(k + ": " + v));
        return true;
    }
}
