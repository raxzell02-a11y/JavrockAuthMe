package id.server.auth;

import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.PrepareAnvilEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

public class JavaCrackAuth extends JavaPlugin implements Listener {

    private File usersFile;
    private FileConfiguration usersConfig;

    private final Set<UUID> pendingLogin = ConcurrentHashMap.newKeySet();
    private final Set<UUID> pendingRegister = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Integer> failedAttempts = new ConcurrentHashMap<>();
    private final Map<UUID, BukkitTask> timeoutTasks = new ConcurrentHashMap<>();
    // Simpan teks terakhir yang diketik pemain di UI Anvil
    private final Map<UUID, String> typedPasswords = new ConcurrentHashMap<>();
    // Penanda pemain yang sengaja ditutup UI-nya setelah berhasil login
    private final Set<UUID> authCompleted = ConcurrentHashMap.newKeySet();

    private final Map<String, Boolean> mojangCache = new ConcurrentHashMap<>();
    private final AtomicInteger recentJoins = new AtomicInteger(0);
    private boolean antibotMode = false;

    private static final String LOGIN_TITLE = ChatColor.DARK_BLUE + "LOGIN " + ChatColor.DARK_GRAY + "| Ketik Password";
    private static final String REGISTER_TITLE = ChatColor.DARK_AQUA + "REGISTER " + ChatColor.DARK_GRAY + "| Password Baru";

    @Override
    public void onEnable() {
        saveDefaultConfig();
        loadUsersFile();

        Bukkit.getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("jcauth")).setExecutor(new AdminCommand(this));
        Objects.requireNonNull(getCommand("gantipass")).setExecutor(new PlayerPassCommand(this));

        Bukkit.getScheduler().runTaskTimerAsynchronously(this, () -> {
            int joins = recentJoins.getAndSet(0);
            int limit = getConfig().getInt("settings.antibot.max-joins-per-5s", 5);
            antibotMode = joins > limit;
        }, 100L, 100L);

        getLogger().info("JavaCrackAuth v4.1.0 aktif (UI Anvil GUI tanpa chat, Mojang Check, Bedrock UUID Guard, Anti-Bot).");
    }

    @Override
    public void onDisable() {
        timeoutTasks.values().forEach(BukkitTask::cancel);
        saveUsersFile();
    }

    public void loadUsersFile() {
        usersFile = new File(getDataFolder(), "users.yml");
        if (!usersFile.exists()) {
            try {
                usersFile.getParentFile().mkdirs();
                usersFile.createNewFile();
            } catch (IOException e) {
                e.printStackTrace();
            }
        }
        usersConfig = YamlConfiguration.loadConfiguration(usersFile);
    }

    public void saveUsersFile() {
        try {
            usersConfig.save(usersFile);
        } catch (IOException e) {
            e.printStackTrace();
        }
    }

    public String color(String msg) {
        return ChatColor.translateAlternateColorCodes('&', msg);
    }

    public String hashPassword(String password) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] hash = md.digest(password.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder();
            for (byte b : hash) hex.append(String.format("%02x", b));
            return hex.toString();
        } catch (NoSuchAlgorithmException e) {
            return password;
        }
    }

    private boolean isBedrock(UUID uuid) {
        return uuid.getMostSignificantBits() == 0L;
    }

    public boolean isMojangAccount(String username) {
        String lower = username.toLowerCase();
        if (mojangCache.containsKey(lower)) {
            return mojangCache.get(lower);
        }
        if (!getConfig().getBoolean("settings.check-mojang-api", true)) {
            return false;
        }
        try {
            URL url = new URL("https://api.mojang.com/users/profiles/minecraft/" + username);
            HttpURLConnection conn = (HttpURLConnection) url.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(3000);
            conn.setReadTimeout(3000);
            int code = conn.getResponseCode();
            boolean existsInMojang = (code == 200);
            mojangCache.put(lower, existsInMojang);
            return existsInMojang;
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isVerifiedPremium(Player player) {
        if (player.getUniqueId().version() == 4) {
            return true;
        }
        String lowerName = player.getName().toLowerCase();
        return usersConfig.getBoolean("premium." + lowerName, false);
    }

    /**
     * Membuka UI Anvil GUI dengan kolom ketik untuk Login atau Register tanpa perlu membuka chat.
     */
    private void openAuthUI(Player player, boolean isRegister, String subtitleHint) {
        if (!player.isOnline()) return;
        UUID uuid = player.getUniqueId();
        typedPasswords.put(uuid, "");

        String title = isRegister ? REGISTER_TITLE : LOGIN_TITLE;
        Inventory inv = Bukkit.createInventory(player, org.bukkit.event.inventory.InventoryType.ANVIL, title);

        ItemStack paper = new ItemStack(Material.PAPER);
        ItemMeta meta = paper.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(isRegister ? "KetikPasswordBaru" : "KetikPassword");
            List<String> lore = new ArrayList<>();
            lore.add(color("&7Ketik password kamu di kolom atas"));
            lore.add(color("&7lalu klik item hasil di sebelah kanan."));
            if (subtitleHint != null && !subtitleHint.isEmpty()) {
                lore.add(color(subtitleHint));
            }
            meta.setLore(lore);
            paper.setItemMeta(meta);
        }

        inv.setItem(0, paper);
        player.openInventory(inv);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onPreLogin(AsyncPlayerPreLoginEvent event) {
        String name = event.getName();
        UUID uuid = event.getUniqueId();
        String lowerName = name.toLowerCase();
        String prefix = getConfig().getString("settings.bedrock-prefix", ".");

        // 1. Anti-Bot
        if (getConfig().getBoolean("settings.antibot.enabled", true)) {
            recentJoins.incrementAndGet();
            if (antibotMode) {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                        color(getConfig().getString("messages.kick-antibot")));
                return;
            }
            int minLen = getConfig().getInt("settings.antibot.min-name-length", 3);
            int maxLen = getConfig().getInt("settings.antibot.max-name-length", 16);
            if (name.length() < minLen || name.length() > maxLen) {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                        color("&cUsername tidak valid."));
                return;
            }
        }

        boolean bedrock = isBedrock(uuid);

        // 2. Blokir awalan titik (.) untuk SEMUA non-Bedrock (Java Crack maupun Java Premium)
        if (!bedrock && name.startsWith(prefix)) {
            event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                    color(getConfig().getString("messages.kick-dot-prefix")));
            return;
        }

        // 3. Cek Mojang & proteksi username Premium (tanpa cek IP)
        if (!bedrock) {
            boolean isOnlineSession = (uuid.version() == 4);
            boolean isStoredPremium = usersConfig.getBoolean("premium." + lowerName, false);

            if (isOnlineSession) {
                if (!isStoredPremium) {
                    usersConfig.set("premium." + lowerName, true);
                    usersConfig.set("crack." + lowerName, null);
                    saveUsersFile();
                }
                return;
            }

            if (isStoredPremium && getConfig().getBoolean("settings.kick-if-stored-premium", true)) {
                event.disallow(AsyncPlayerPreLoginEvent.Result.KICK_OTHER,
                        color(getConfig().getString("messages.kick-premium-taken")));
                return;
            }

            boolean existsInMojang = isMojangAccount(name);
            if (existsInMojang && getConfig().getBoolean("settings.auto-trust-mojang-name", false)) {
                usersConfig.set("premium." + lowerName, true);
                usersConfig.set("crack." + lowerName, null);
                saveUsersFile();
            }
        }
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        String name = player.getName();
        UUID uuid = player.getUniqueId();
        String lowerName = name.toLowerCase();

        authCompleted.remove(uuid);

        // 1. Bedrock asli (Floodgate UUID) langsung masuk tanpa login
        if (isBedrock(uuid)) {
            player.sendMessage(color("&aSelamat datang, pemain Bedrock! Masuk otomatis tanpa login."));
            return;
        }

        // 2. Java Premium terverifikasi langsung masuk tanpa login
        if (isVerifiedPremium(player)) {
            player.sendMessage(color("&aSelamat datang! Akun Java Premium terverifikasi otomatis tanpa login."));
            return;
        }

        // 3. Java Crack wajib login / register melalui UI Anvil (tanpa chat)
        boolean registered = usersConfig.contains("crack." + lowerName + ".password");
        if (registered) {
            pendingLogin.add(uuid);
        } else {
            pendingRegister.add(uuid);
        }

        // Buka UI kolom ketik beberapa tick setelah join agar client selesai memuat
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && (pendingLogin.contains(uuid) || pendingRegister.contains(uuid))) {
                openAuthUI(player, !registered, "");
            }
        }, 10L);

        int timeoutSec = getConfig().getInt("settings.login-timeout-seconds", 120);
        BukkitTask task = Bukkit.getScheduler().runTaskLater(this, () -> {
            if (player.isOnline() && (pendingLogin.contains(uuid) || pendingRegister.contains(uuid))) {
                player.kickPlayer(color(getConfig().getString("messages.kick-timeout")));
            }
        }, timeoutSec * 20L);
        timeoutTasks.put(uuid, task);
    }

    /**
     * Menangkap teks yang diketik di dalam UI Anvil dan menampilkan tombol konfirmasi di slot hasil (slot 2).
     */
    @EventHandler
    public void onPrepareAnvil(PrepareAnvilEvent event) {
        if (!(event.getView().getPlayer() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        if (!pendingLogin.contains(uuid) && !pendingRegister.contains(uuid)) return;

        AnvilView view = event.getView();
        String renameText = view.getRenameText();
        if (renameText != null) {
            typedPasswords.put(uuid, renameText.trim());
        }

        boolean isReg = pendingRegister.contains(uuid);
        ItemStack confirm = new ItemStack(Material.LIME_CONCRETE);
        ItemMeta meta = confirm.getItemMeta();
        if (meta != null) {
            meta.setDisplayName(color(isReg ? "&a&lKLIK UNTUK REGISTER" : "&a&lKLIK UNTUK LOGIN"));
            List<String> lore = new ArrayList<>();
            lore.add(color("&7Password terketik: &f" + maskPassword(renameText)));
            lore.add(color("&eKlik di sini untuk konfirmasi!"));
            meta.setLore(lore);
            confirm.setItemMeta(meta);
        }

        // Pastikan tidak memungut biaya level EXP
        view.setRepairCost(0);
        event.setResult(confirm);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        if (!pendingLogin.contains(uuid) && !pendingRegister.contains(uuid)) return;

        event.setCancelled(true);

        if (!(event.getInventory() instanceof AnvilInventory)) return;

        // Hanya proses ketika pemain klik slot hasil (slot 2)
        if (event.getRawSlot() != 2) return;

        String input = typedPasswords.getOrDefault(uuid, "").trim();
        String lowerName = player.getName().toLowerCase();

        // Abaikan jika pemain belum mengganti teks placeholder
        if (input.isEmpty() || input.equalsIgnoreCase("KetikPassword") || input.equalsIgnoreCase("KetikPasswordBaru")) {
            player.sendMessage(color("&c[Auth] Silakan ketik password terlebih dahulu di kolom atas!"));
            return;
        }

        if (pendingRegister.contains(uuid)) {
            if (input.length() < 4) {
                player.sendMessage(color("&c[Auth] Password minimal 4 karakter!"));
                return;
            }
            usersConfig.set("crack." + lowerName + ".password", hashPassword(input));
            saveUsersFile();

            pendingRegister.remove(uuid);
            typedPasswords.remove(uuid);
            authCompleted.add(uuid);
            cancelTimeout(uuid);

            Bukkit.getScheduler().runTask(this, () -> {
                player.closeInventory();
                player.sendMessage(color("&a[Auth] Registrasi berhasil! Selamat bermain."));
            });
            return;
        }

        if (pendingLogin.contains(uuid)) {
            String savedHash = usersConfig.getString("crack." + lowerName + ".password", "");
            if (hashPassword(input).equals(savedHash)) {
                pendingLogin.remove(uuid);
                failedAttempts.remove(uuid);
                typedPasswords.remove(uuid);
                authCompleted.add(uuid);
                cancelTimeout(uuid);

                Bukkit.getScheduler().runTask(this, () -> {
                    player.closeInventory();
                    player.sendMessage(color("&a[Auth] Login berhasil! Selamat bermain."));
                });
            } else {
                int attempts = failedAttempts.getOrDefault(uuid, 0) + 1;
                failedAttempts.put(uuid, attempts);
                int max = getConfig().getInt("settings.max-attempts", 3);

                if (attempts >= max) {
                    Bukkit.getScheduler().runTask(this, () ->
                            player.kickPlayer(color(getConfig().getString("messages.kick-wrong-pass"))));
                } else {
                    int sisa = max - attempts;
                    player.sendMessage(color("&c[Auth] Password salah! Sisa percobaan: " + sisa));
                    Bukkit.getScheduler().runTask(this, () ->
                            openAuthUI(player, false, "&cPassword salah! Sisa: " + sisa));
                }
            }
        }
    }

    /**
     * Jika pemain menutup UI (tekan ESC) sebelum selesai login/register, buka kembali UI-nya.
     */
    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (!(event.getPlayer() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        if (authCompleted.contains(uuid)) return;

        if (pendingLogin.contains(uuid) || pendingRegister.contains(uuid)) {
            boolean isReg = pendingRegister.contains(uuid);
            Bukkit.getScheduler().runTaskLater(this, () -> {
                if (player.isOnline() && (pendingLogin.contains(uuid) || pendingRegister.contains(uuid))) {
                    openAuthUI(player, isReg, "&eJangan tutup menu sebelum selesai!");
                }
            }, 5L);
        }
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void onChat(AsyncPlayerChatEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (pendingLogin.contains(uuid) || pendingRegister.contains(uuid)) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(color("&c[Auth] Gunakan kolom ketik pada UI untuk Login/Register!"));
        }
    }

    @EventHandler
    public void onMove(PlayerMoveEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (pendingLogin.contains(uuid) || pendingRegister.contains(uuid)) {
            if (event.getFrom().getX() != event.getTo().getX() || event.getFrom().getZ() != event.getTo().getZ()) {
                event.setTo(event.getFrom());
            }
        }
    }

    @EventHandler
    public void onCommand(PlayerCommandPreprocessEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        if (pendingLogin.contains(uuid) || pendingRegister.contains(uuid)) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(color("&c[Auth] Selesaikan Login/Register di UI terlebih dahulu!"));
        }
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        pendingLogin.remove(uuid);
        pendingRegister.remove(uuid);
        failedAttempts.remove(uuid);
        typedPasswords.remove(uuid);
        authCompleted.remove(uuid);
        cancelTimeout(uuid);
    }

    private void cancelTimeout(UUID uuid) {
        BukkitTask task = timeoutTasks.remove(uuid);
        if (task != null) task.cancel();
    }

    private String maskPassword(String text) {
        if (text == null || text.isEmpty()) return "-";
        return "*".repeat(Math.min(text.length(), 16));
    }

    public FileConfiguration getUsersConfig() {
        return usersConfig;
    }

    public void clearCache(String username) {
        mojangCache.remove(username.toLowerCase());
    }
}
