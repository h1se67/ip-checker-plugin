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
import org.bukkit.event.player.PlayerResourcePackStatusEvent;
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
        InetSocketAddress real = p.getAddress();
        if (real != null && real.getAddress() != null) {
            String ip = real.getAddress().getHostAddress();
            data.set(path + ".ip", ip);
            String key = ipKey(ip);
            List<String> sameIp = new ArrayList<>(data.getStringList(key));
            if (!sameIp.contains(path)) sameIp.add(path);
            data.set(key, sameIp);
            List<String> history = new ArrayList<>(data.getStringList(path + ".ipHistory"));
            if (!history.contains(ip)) {
                history.add(ip);
                if (history.size() > 5) history.remove(0);
                data.set(path + ".ipHistory", history);
            }
        }
        data.set(path + ".joins", data.getInt(path + ".joins") + 1);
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
            data.set(path + ".device", device(p));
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
                "http://ip-api.com/json/" + ip.getHostAddress()
                + "?fields=status,country,city,isp,org,proxy,hosting,mobile&lang=ru"))
                .timeout(Duration.ofSeconds(5)).build();
        http.sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenAccept(response -> {
            if (response.statusCode() != 200) return;
            JsonObject json = JsonParser.parseString(response.body()).getAsJsonObject();
            if (!"success".equals(json.get("status").getAsString())) return;
            String country = json.get("country").getAsString();
            String city = json.get("city").getAsString();
            String isp = json.get("isp").getAsString();
            String org = json.get("org").getAsString();
            boolean proxy = json.get("proxy").getAsBoolean();   // VPN / публичный прокси
            boolean hosting = json.get("hosting").getAsBoolean(); // серверный / дата-центр, не домашний интернет
            boolean mobile = json.get("mobile").getAsBoolean();
            Bukkit.getScheduler().runTask(this, () -> {
                data.set(path + ".country", country);
                data.set(path + ".city", city);
                data.set(path + ".isp", isp);
                data.set(path + ".org", org);
                data.set(path + ".proxy", proxy || hosting);
                data.set(path + ".mobile", mobile);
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
        if (event.getInventory().getHolder() instanceof AdminMenu admin) {
            event.setCancelled(true);
            Player viewer = (Player) event.getWhoClicked();
            if (!viewer.hasPermission("sourcesurvey.admin")) return;
            int clicked = event.getRawSlot();
            int index = admin.page * 45 + clicked;
            if (clicked >= 0 && clicked < 45 && index < admin.ids.size()) {
                info(admin.ids.get(index)).forEach(viewer::sendMessage);
            } else if (clicked == 45 && admin.page > 0) {
                Bukkit.getScheduler().runTask(this, () -> openAdmin(viewer, admin.page - 1));
            } else if (clicked == 53 && (admin.page + 1) * 45 < admin.ids.size()) {
                Bukkit.getScheduler().runTask(this, () -> openAdmin(viewer, admin.page + 1));
            }
            return;
        }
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
        var holder = event.getInventory().getHolder();
        if (holder instanceof Menu || holder instanceof AdminMenu) event.setCancelled(true);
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
    public void onPack(PlayerResourcePackStatusEvent event) {
        String path = event.getPlayer().getUniqueId().toString();
        data.set(path + ".resourcePack", event.getStatus().name());
        save();
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        Player p = event.getPlayer();
        typing.remove(p.getUniqueId());
        String path = p.getUniqueId().toString();
        data.set(path + ".lastSeen", now());
        data.set(path + ".minutes", p.getStatistic(org.bukkit.Statistic.PLAY_ONE_MINUTE) / 1200);
        save();
    }

    private void answer(Player p, String text) {
        data.set(p.getUniqueId() + ".answer", text);
        save();
        p.sendMessage(Component.text("Спасибо за ответ!", NamedTextColor.GREEN));
        Bukkit.broadcast(Component.text(p.getName() + " узнал о сервере: " + text, NamedTextColor.GRAY),
                "sourcesurvey.admin");
    }

    private static final class AdminMenu implements InventoryHolder {
        private Inventory inventory;
        private int page;
        private List<String> ids;
        @Override public Inventory getInventory() { return inventory; }
    }

    private boolean isPlayerKey(String id) {
        try { UUID.fromString(id); return true; }
        catch (IllegalArgumentException e) { return false; }
    }

    private String ipKey(String ip) {
        return "ips." + ip.replace('.', '_').replace(':', '-');
    }

    /** Другие игроки, заходившие с того же IP — явный признак второго аккаунта. */
    private List<String> altsOf(String id) {
        String ip = data.getString(id + ".ip");
        if (ip == null) return List.of();
        List<String> result = new ArrayList<>();
        for (String other : data.getStringList(ipKey(ip))) {
            if (!other.equals(id)) result.add(data.getString(other + ".name", other));
        }
        return result;
    }

    private static String now() {
        return new java.text.SimpleDateFormat("dd.MM.yyyy HH:mm").format(new Date());
    }

    private String device(Player p) {
        try {
            Class<?> api = Class.forName("org.geysermc.floodgate.api.FloodgateApi");
            Object instance = api.getMethod("getInstance").invoke(null);
            Object bedrock = api.getMethod("getPlayer", UUID.class).invoke(instance, p.getUniqueId());
            if (bedrock != null) {
                return "Bedrock: " + Class.forName("org.geysermc.floodgate.api.player.FloodgatePlayer")
                        .getMethod("getDeviceOs").invoke(bedrock);
            }
        } catch (ReflectiveOperationException ignored) {
            // Floodgate не установлен
        }
        String brand = String.valueOf(p.getClientBrandName()).toLowerCase(Locale.ROOT);
        return brand.contains("geyser") ? "Bedrock (телефон, консоль или ПК)" : "Java (обычно ПК)";
    }

    private List<String> info(String id) {
        Player online = Bukkit.getPlayer(UUID.fromString(id));
        List<String> lines = new ArrayList<>();
        lines.add("--- SourceSurvey v4: " + data.getString(id + ".name", "?") + " ---");
        lines.add(online != null ? "Онлайн, пинг " + online.getPing() + " мс"
                : "Не в сети, был: " + data.getString(id + ".lastSeen", "?"));
        lines.add("Откуда узнал: " + data.getString(id + ".answer", "не ответил"));
        lines.add("Страна: " + data.getString(id + ".country", "неизвестна")
                + ", город: " + data.getString(id + ".city", "неизвестен"));
        lines.add("Устройство: " + data.getString(id + ".device", "?"));
        lines.add("Клиент: " + data.getString(id + ".client", "?")
                + ", язык: " + data.getString(id + ".language", "?"));
        lines.add("Адрес входа: " + data.getString(id + ".address", "?"));
        lines.add("Заходил раз: " + data.getInt(id + ".joins", 0)
                + ", ресурспак: " + data.getString(id + ".resourcePack", "нет данных"));
        List<String> ipHistory = data.getStringList(id + ".ipHistory");
        if (ipHistory.size() > 1) {
            lines.add("Менял IP (" + ipHistory.size() + "): возможен VPN или смена сети");
        }
        List<String> alts = altsOf(id);
        if (!alts.isEmpty()) {
            lines.add("С этого же IP заходили: " + String.join(", ", alts));
        }
        lines.add("Провайдер: " + data.getString(id + ".isp", "?")
                + (data.getBoolean(id + ".mobile") ? " (мобильный интернет)" : ""));
        if (data.getBoolean(id + ".proxy")) {
            lines.add("§cВНИМАНИЕ: похоже на VPN / прокси / дата-центр, а не домашний интернет!");
        }
        lines.add("Первый вход: " + data.getString(id + ".firstJoin", "?"));
        int minutes = online != null ? online.getStatistic(org.bukkit.Statistic.PLAY_ONE_MINUTE) / 1200
                : data.getInt(id + ".minutes");
        lines.add("Наиграно: " + minutes / 60 + " ч " + minutes % 60 + " мин");
        return lines;
    }

    private Map<String, Integer> stats() {
        Map<String, Integer> stats = new TreeMap<>();
        for (String id : data.getKeys(false)) {
            if (!isPlayerKey(id)) continue;
            String answer = data.getString(id + ".answer", "не ответил");
            stats.merge(answer.startsWith("Другое") ? "Другое" : answer, 1, Integer::sum);
        }
        return stats;
    }

    private ItemStack button(Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material);
        item.editMeta(meta -> {
            meta.displayName(Component.text(title, NamedTextColor.YELLOW));
            meta.lore(lore.stream().map(line -> (Component) Component.text(line, NamedTextColor.GRAY)).toList());
        });
        return item;
    }

    private void openAdmin(Player viewer, int page) {
        AdminMenu menu = new AdminMenu();
        menu.page = page;
        menu.ids = new ArrayList<>(data.getKeys(false).stream().filter(this::isPlayerKey).toList());
        // сначала те, кто сейчас в сети
        menu.ids.sort(Comparator.comparing((String id) -> Bukkit.getPlayer(UUID.fromString(id)) == null));
        menu.inventory = Bukkit.createInventory(menu, 54, Component.text("Игроки, стр. " + (page + 1)));
        for (int i = 0; i < 45 && page * 45 + i < menu.ids.size(); i++) {
            String id = menu.ids.get(page * 45 + i);
            List<String> lines = info(id);
            ItemStack head = button(Material.PLAYER_HEAD, data.getString(id + ".name", "?"),
                    lines.subList(1, lines.size()));
            head.editMeta(org.bukkit.inventory.meta.SkullMeta.class,
                    meta -> meta.setOwningPlayer(Bukkit.getOfflinePlayer(UUID.fromString(id))));
            menu.inventory.setItem(i, head);
        }
        menu.inventory.setItem(45, button(Material.ARROW, "Назад", List.of()));
        List<String> altGroups = new ArrayList<>();
        for (String key : data.getConfigurationSection("ips") == null ? List.<String>of()
                : data.getConfigurationSection("ips").getKeys(false)) {
            List<String> group = data.getStringList("ips." + key);
            if (group.size() < 2) continue;
            List<String> names = group.stream().map(gid -> data.getString(gid + ".name", gid)).toList();
            altGroups.add(String.join(" + ", names));
        }
        menu.inventory.setItem(48, button(Material.NAME_TAG, "Возможные альты (" + altGroups.size() + ")",
                altGroups.isEmpty() ? List.of("Совпадений по IP не найдено") : altGroups));
        menu.inventory.setItem(49, button(Material.BOOK, "Откуда приходят",
                stats().entrySet().stream().map(e -> e.getKey() + ": " + e.getValue()).toList()));
        menu.inventory.setItem(53, button(Material.ARROW, "Вперёд", List.of()));
        viewer.openInventory(menu.inventory);
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length > 0) {
            for (String id : data.getKeys(false)) {
                if (!isPlayerKey(id)) continue;
                if (data.getString(id + ".name", "").equalsIgnoreCase(args[0])) {
                    info(id).forEach(sender::sendMessage);
                    return true;
                }
            }
            sender.sendMessage("Игрок не найден.");
        } else if (sender instanceof Player p) {
            openAdmin(p, 0);
        } else {
            stats().forEach((k, v) -> sender.sendMessage(k + ": " + v));
        }
        return true;
    }
}
