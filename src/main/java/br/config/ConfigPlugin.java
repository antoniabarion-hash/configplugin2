package br.config;

import io.papermc.paper.chat.ChatRenderer;
import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import net.kyori.adventure.text.format.TextColor;
import net.kyori.adventure.text.format.TextDecoration;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.block.Block;
import org.bukkit.block.data.type.RespawnAnchor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Enemy;
import org.bukkit.entity.Entity;
import org.bukkit.entity.EntityType;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.CreatureSpawnEvent;
import org.bukkit.event.entity.EntityDamageEvent.DamageCause;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scoreboard.Scoreboard;
import org.bukkit.scoreboard.Team;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

public final class ConfigPlugin extends JavaPlugin implements Listener, CommandExecutor {

    /** Opcoes liga/desliga. def = valor padrao. */
    private enum Setting {
        MONSTERS("monsters", true),
        PHANTOMS("phantoms", true),
        FAST_CRYSTAL("fast_crystal", false),
        FAST_ANCHOR("fast_anchor", false),
        NIGHT_VISION("night_vision", false);

        final String key;
        final boolean def;

        Setting(String key, boolean def) {
            this.key = key;
            this.def = def;
        }
    }

    /** Identifica os nossos menus. */
    private static final class MenuHolder implements InventoryHolder {
        final boolean tags;
        Inventory inv;

        MenuHolder(boolean tags) {
            this.tags = tags;
        }

        @Override
        public Inventory getInventory() {
            return inv;
        }
    }

    /** Ponte com o plugin Tagg (usa a API dele por reflexao, sem precisar do jar para compilar). */
    private static final class TaggHook {
        final Plugin plugin;
        final Object api;
        final Method hasTag;
        final Method component;

        TaggHook(Plugin plugin, Object api, Method hasTag, Method component) {
            this.plugin = plugin;
            this.api = api;
            this.hasTag = hasTag;
            this.component = component;
        }

        @SuppressWarnings("unchecked")
        static TaggHook create() {
            Plugin t = Bukkit.getPluginManager().getPlugin("Tagg");
            if (t == null || !t.isEnabled()) {
                return null;
            }
            try {
                Class<?> cls = Class.forName("com.tagg.api.TaggApi", true, t.getClass().getClassLoader());
                Object api = Bukkit.getServicesManager().load((Class<Object>) cls);
                if (api == null) {
                    return null;
                }
                Method has = cls.getMethod("hasTag", Player.class, String.class);
                Method comp = cls.getMethod("tagComponent", String.class);
                return new TaggHook(t, api, has, comp);
            } catch (ReflectiveOperationException | RuntimeException ex) {
                return null;
            }
        }

        boolean hasTag(Player p, String key) {
            try {
                return Boolean.TRUE.equals(hasTag.invoke(api, p, key));
            } catch (ReflectiveOperationException | RuntimeException ex) {
                return false;
            }
        }

        Component component(String key) {
            try {
                Object o = component.invoke(api, key);
                if (o instanceof Component c) {
                    return c;
                }
            } catch (ReflectiveOperationException | RuntimeException ignored) {
                // cai no texto simples
            }
            return Component.text("[" + key + "]");
        }
    }

    private static final String TEAM_PREFIX = "cfgtag_";
    private static final Set<String> SPAWN_REASONS =
            Set.of("NATURAL", "PATROL", "VILLAGE_INVASION", "REINFORCEMENTS", "JOCKEY", "TRAP");
    private static final Set<EntityType> BOSSES =
            Set.of(EntityType.ENDER_DRAGON, EntityType.WITHER, EntityType.ELDER_GUARDIAN, EntityType.WARDEN);

    private TaggHook tagg;
    private File dataFile;
    private YamlConfiguration data;

    private final Map<UUID, String> tagCache = new ConcurrentHashMap<>();
    private final Map<UUID, Deque<Long>> crystalHits = new HashMap<>();
    private final Map<UUID, Long> crystalPause = new HashMap<>();

    // ------------------------------------------------------------------ ciclo de vida

    @Override
    public void onEnable() {
        saveDefaultConfig();
        dataFile = new File(getDataFolder(), "data.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);

        getCommand("config").setExecutor(this);
        Bukkit.getPluginManager().registerEvents(this, this);

        tagg = TaggHook.create();
        if (tagg == null) {
            getLogger().warning("Plugin Tagg nao encontrado: o menu de Tags ficara indisponivel.");
        } else {
            // O Tagg reaplica TODAS as tags no TAB a cada 2s. Cancelamos esse timer e
            // passamos a mostrar apenas a tag escolhida (o chat tambem e sobrescrito abaixo).
            Bukkit.getScheduler().cancelTasks(tagg.plugin);
        }

        // A cada 2s: reaplica a tag escolhida e a visao noturna infinita (ex: depois de tomar leite)
        Bukkit.getScheduler().runTaskTimer(this, () -> {
            for (Player p : Bukkit.getOnlinePlayers()) {
                applyTag(p);
                if (get(p, Setting.NIGHT_VISION)) {
                    applyNightVision(p);
                }
            }
        }, 40L, 40L);

        for (Player p : Bukkit.getOnlinePlayers()) {
            loadPlayer(p);
        }
    }

    @Override
    public void onDisable() {
        saveData();
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("Apenas jogadores podem usar este comando.");
            return true;
        }
        openMain(p);
        return true;
    }

    // ------------------------------------------------------------------ dados

    private String path(UUID id, String key) {
        return "players." + id + "." + key;
    }

    private boolean get(Player p, Setting s) {
        return data.getBoolean(path(p.getUniqueId(), s.key), s.def);
    }

    private void set(Player p, Setting s, boolean value) {
        data.set(path(p.getUniqueId(), s.key), value);
        saveData();
    }

    private void saveData() {
        try {
            data.save(dataFile);
        } catch (IOException ex) {
            getLogger().warning("Nao foi possivel salvar data.yml: " + ex.getMessage());
        }
    }

    // ------------------------------------------------------------------ itens do menu

    private static Component txt(String s, TextColor c) {
        return Component.text(s, c).decoration(TextDecoration.ITALIC, false);
    }

    private static Component line() {
        return Component.empty().decoration(TextDecoration.ITALIC, false);
    }

    private static Component status(boolean on) {
        return line()
                .append(Component.text("Status: ", NamedTextColor.GRAY))
                .append(Component.text(on ? "Ativado" : "Desativado", on ? NamedTextColor.GREEN : NamedTextColor.RED));
    }

    private static ItemStack item(Material m, Component name, List<Component> lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(name);
        meta.lore(lore);
        it.setItemMeta(meta);
        return it;
    }

    private ItemStack toggleItem(Material m, String name, String[] desc, boolean on) {
        List<Component> lore = new ArrayList<>();
        lore.add(Component.empty());
        for (String d : desc) {
            lore.add(txt(d, NamedTextColor.GRAY));
        }
        lore.add(Component.empty());
        lore.add(status(on));
        lore.add(Component.empty());
        lore.add(txt("Clique para alternar", NamedTextColor.DARK_GRAY));
        return item(m, txt(name, NamedTextColor.WHITE), lore);
    }

    private ItemStack filler() {
        return item(Material.BLACK_STAINED_GLASS_PANE, txt(" ", NamedTextColor.BLACK), new ArrayList<>());
    }

    // ------------------------------------------------------------------ menu principal

    private void openMain(Player p) {
        MenuHolder h = new MenuHolder(false);
        Inventory inv = Bukkit.createInventory(h, 27, Component.text("Configurações"));
        h.inv = inv;
        fillMain(inv, p);
        p.openInventory(inv);
    }

    private void fillMain(Inventory inv, Player p) {
        for (int i = 0; i < inv.getSize(); i++) {
            inv.setItem(i, filler());
        }

        inv.setItem(10, toggleItem(Material.ZOMBIE_HEAD, "Monstros por perto",
                new String[]{"Caso desativado alguns mobs hostis não",
                        "serão spawnados por perto, exceto bosses."},
                get(p, Setting.MONSTERS)));

        inv.setItem(11, toggleItem(Material.PHANTOM_MEMBRANE, "Phantoms por perto",
                new String[]{"Caso desativado os phantoms não serão",
                        "spawnados por perto."},
                get(p, Setting.PHANTOMS)));

        int maxHits = getConfig().getInt("fast-crystal.max-por-segundo", 3);
        inv.setItem(12, toggleItem(Material.END_CRYSTAL, "Fast Crystal",
                new String[]{"Ativado: crystal mais rápido, sem delay",
                        "para estourar. Depois de " + maxHits + " seguidos em 1s,",
                        "o modo rápido pausa por um instante."},
                get(p, Setting.FAST_CRYSTAL)));

        inv.setItem(13, toggleItem(Material.RESPAWN_ANCHOR, "Fast Anchor",
                new String[]{"Ativado: coloque glowstone na anchor e",
                        "bata de novo para ela explodir sozinha."},
                get(p, Setting.FAST_ANCHOR)));

        // Tags
        String cur = tagCache.get(p.getUniqueId());
        List<Component> tagLore = new ArrayList<>();
        tagLore.add(Component.empty());
        tagLore.add(txt("Escolha a tag que aparece na frente do", NamedTextColor.GRAY));
        tagLore.add(txt("seu nick no chat e acima da cabeça.", NamedTextColor.GRAY));
        tagLore.add(Component.empty());
        if (cur != null && tagAllowed(p, cur)) {
            tagLore.add(line().append(Component.text("Status: ", NamedTextColor.GRAY))
                    .append(Component.text("Ativado ", NamedTextColor.GREEN))
                    .append(tagComponent(cur)));
        } else {
            tagLore.add(status(false));
        }
        tagLore.add(Component.empty());
        tagLore.add(txt("Clique para escolher", NamedTextColor.DARK_GRAY));
        inv.setItem(14, item(Material.NAME_TAG, txt("Tags", NamedTextColor.WHITE), tagLore));

        inv.setItem(15, toggleItem(Material.GOLDEN_CARROT, "Visão Noturna",
                new String[]{"Ativado: visão noturna infinita.",
                        "Desativado: remove o efeito."},
                get(p, Setting.NIGHT_VISION)));
    }

    // ------------------------------------------------------------------ menu de tags

    private Component tagComponent(String id) {
        return tagg == null ? Component.text("[" + id + "]") : tagg.component(id);
    }

    private boolean tagAllowed(Player p, String id) {
        return tagg != null && tagg.hasTag(p, id);
    }

    /** Tags que o jogador possui no Tagg (nomes lidos do tags.yml, posse conferida pela API). */
    private List<String> tagsOf(Player p) {
        List<String> out = new ArrayList<>();
        if (tagg == null) {
            return out;
        }
        File f = new File(tagg.plugin.getDataFolder(), "tags.yml");
        ConfigurationSection sec = YamlConfiguration.loadConfiguration(f).getConfigurationSection("tags");
        if (sec == null) {
            return out;
        }
        for (String id : sec.getKeys(false)) {
            if (tagAllowed(p, id)) {
                out.add(id);
            }
        }
        return out;
    }

    private void openTags(Player p) {
        MenuHolder h = new MenuHolder(true);
        Inventory inv = Bukkit.createInventory(h, 54, Component.text("Suas Tags"));
        h.inv = inv;
        fillTags(inv, p);
        p.openInventory(inv);
    }

    private void fillTags(Inventory inv, Player p) {
        inv.clear();
        List<String> ids = tagsOf(p);
        String cur = tagCache.get(p.getUniqueId());

        if (ids.isEmpty()) {
            String msg = tagg == null ? "Plugin Tagg não encontrado" : "Você não possui tags";
            inv.setItem(22, item(Material.BARRIER, txt(msg, NamedTextColor.RED), new ArrayList<>()));
        }

        for (int i = 0; i < ids.size() && i < 45; i++) {
            String id = ids.get(i);
            boolean on = id.equals(cur);
            Component tag = tagComponent(id);

            List<Component> lore = new ArrayList<>();
            lore.add(Component.empty());
            lore.add(line().append(Component.text("Chat: ", NamedTextColor.GRAY))
                    .append(tag).append(Component.text(" " + p.getName() + ": oi", NamedTextColor.WHITE)));
            lore.add(line().append(Component.text("Cabeça: ", NamedTextColor.GRAY))
                    .append(tag).append(Component.text(" " + p.getName(), NamedTextColor.WHITE)));
            lore.add(Component.empty());
            lore.add(status(on));
            lore.add(Component.empty());
            lore.add(txt(on ? "Clique para remover" : "Clique para usar", NamedTextColor.DARK_GRAY));

            ItemStack it = item(Material.NAME_TAG, line().append(tag), lore);
            if (on) {
                ItemMeta meta = it.getItemMeta();
                meta.setEnchantmentGlintOverride(true);
                it.setItemMeta(meta);
            }
            inv.setItem(i, it);
        }

        inv.setItem(49, item(Material.ARROW, txt("Voltar", NamedTextColor.YELLOW), new ArrayList<>()));
    }

    /** Aplica a tag escolhida: acima da cabeça (team prefix) e na lista de jogadores. */
    private void applyTag(Player p) {
        Scoreboard sb = Bukkit.getScoreboardManager().getMainScoreboard();
        for (Team t : sb.getTeams()) {
            if (t.getName().startsWith(TEAM_PREFIX)) {
                t.removeEntry(p.getName());
            }
        }

        String id = tagCache.get(p.getUniqueId());
        if (id != null && !tagAllowed(p, id)) {
            // perdeu a tag (ex: /tagg tirar): limpa a escolha
            tagCache.remove(p.getUniqueId());
            data.set(path(p.getUniqueId(), "tag"), null);
            id = null;
        }
        if (id == null) {
            p.playerListName(null);
            return;
        }

        Component prefix = Component.empty().append(tagComponent(id)).append(Component.space());
        Team team = sb.getTeam(TEAM_PREFIX + id);
        if (team == null) {
            team = sb.registerNewTeam(TEAM_PREFIX + id);
        }
        team.prefix(prefix);
        team.addEntry(p.getName());
        p.playerListName(Component.empty().append(prefix).append(Component.text(p.getName())));
    }

    private void setTag(Player p, String idOrNull) {
        if (idOrNull == null) {
            tagCache.remove(p.getUniqueId());
            data.set(path(p.getUniqueId(), "tag"), null);
        } else {
            tagCache.put(p.getUniqueId(), idOrNull);
            data.set(path(p.getUniqueId(), "tag"), idOrNull);
        }
        saveData();
        applyTag(p);
    }

    // ------------------------------------------------------------------ cliques no menu

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getInventory().getHolder() instanceof MenuHolder h)) {
            return;
        }
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) {
            return;
        }
        if (e.getClickedInventory() == null || e.getClickedInventory() != e.getInventory()) {
            return;
        }
        int slot = e.getSlot();

        if (!h.tags) {
            switch (slot) {
                case 10 -> toggle(p, Setting.MONSTERS);
                case 11 -> toggle(p, Setting.PHANTOMS);
                case 12 -> toggle(p, Setting.FAST_CRYSTAL);
                case 13 -> toggle(p, Setting.FAST_ANCHOR);
                case 14 -> {
                    openTags(p);
                    return;
                }
                case 15 -> {
                    toggle(p, Setting.NIGHT_VISION);
                    applyNightVision(p);
                }
                default -> {
                    return;
                }
            }
            fillMain(e.getInventory(), p);
        } else {
            if (slot == 49) {
                openMain(p);
                return;
            }
            List<String> ids = tagsOf(p);
            if (slot < 0 || slot >= ids.size() || slot >= 45) {
                return;
            }
            String id = ids.get(slot);
            if (id.equals(tagCache.get(p.getUniqueId()))) {
                setTag(p, null);
            } else {
                setTag(p, id); // limite de 1: substitui a anterior
            }
            fillTags(e.getInventory(), p);
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getInventory().getHolder() instanceof MenuHolder) {
            e.setCancelled(true);
        }
    }

    private void toggle(Player p, Setting s) {
        set(p, s, !get(p, s));
    }

    // ------------------------------------------------------------------ jogador entra / sai

    private void loadPlayer(Player p) {
        String id = data.getString(path(p.getUniqueId(), "tag"));
        if (id != null) {
            tagCache.put(p.getUniqueId(), id);
        }
        applyTag(p);
        applyNightVision(p);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> loadPlayer(p));
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        crystalHits.remove(id);
        crystalPause.remove(id);
    }

    @EventHandler
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Bukkit.getScheduler().runTask(this, () -> applyNightVision(p));
    }

    // ------------------------------------------------------------------ visao noturna

    private void applyNightVision(Player p) {
        boolean on = get(p, Setting.NIGHT_VISION);
        PotionEffect cur = p.getPotionEffect(PotionEffectType.NIGHT_VISION);
        if (on) {
            if (cur == null || cur.getDuration() != -1) {
                p.addPotionEffect(new PotionEffect(PotionEffectType.NIGHT_VISION, -1, 0, false, false, true));
            }
        } else if (cur != null && cur.getDuration() == -1) {
            p.removePotionEffect(PotionEffectType.NIGHT_VISION);
        }
    }

    // ------------------------------------------------------------------ chat

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (tagg == null) {
            return;
        }
        String id = tagCache.get(p.getUniqueId());
        // Sobrescreve o renderer do Tagg (que mostra todas as tags): so a escolhida aparece
        Component tag = id == null ? Component.empty() : tagComponent(id);
        boolean hasTag = id != null;
        // Root vazio: a cor da tag nao "vaza" para o nick nem para a mensagem
        e.renderer(ChatRenderer.viewerUnaware((source, name, message) -> {
            Component out = Component.empty();
            if (hasTag) {
                out = out.append(tag).append(Component.space());
            }
            return out.append(name)
                    .append(Component.text(": ", NamedTextColor.GRAY))
                    .append(message);
        }));
    }

    // ------------------------------------------------------------------ spawn de monstros / phantoms

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onSpawn(CreatureSpawnEvent e) {
        if (!SPAWN_REASONS.contains(e.getSpawnReason().name())) {
            return;
        }
        Entity ent = e.getEntity();
        EntityType type = ent.getType();
        boolean phantom = type == EntityType.PHANTOM;
        if (!phantom && !(ent instanceof Enemy)) {
            return;
        }
        if (BOSSES.contains(type)) {
            return;
        }

        double r = getConfig().getDouble("raio-bloqueio-spawn", 64);
        Location loc = e.getLocation();
        for (Player p : loc.getWorld().getNearbyPlayers(loc, r)) {
            boolean blocked = !get(p, Setting.MONSTERS) || (phantom && !get(p, Setting.PHANTOMS));
            if (blocked) {
                e.setCancelled(true);
                return;
            }
        }
    }

    // ------------------------------------------------------------------ crystal: fast + dano dobrado

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onCrystal(EntityDamageByEntityEvent e) {
        // Dano de explosao de crystal dobrado (todos os crystals, sem config)
        if (e.getDamager().getType() == EntityType.END_CRYSTAL && e.getCause() == DamageCause.ENTITY_EXPLOSION) {
            e.setDamage(e.getDamage() * 2.0);
            return;
        }

        // Fast Crystal: jogador bate no crystal
        Entity victim = e.getEntity();
        if (victim.getType() != EntityType.END_CRYSTAL) {
            return;
        }
        if (!(e.getDamager() instanceof Player p) || !get(p, Setting.FAST_CRYSTAL)) {
            return;
        }

        long now = System.currentTimeMillis();
        UUID id = p.getUniqueId();
        if (now < crystalPause.getOrDefault(id, 0L)) {
            return; // pausado: comportamento normal
        }

        Deque<Long> hits = crystalHits.computeIfAbsent(id, k -> new ArrayDeque<>());
        while (!hits.isEmpty() && now - hits.peekFirst() > 1000L) {
            hits.pollFirst();
        }
        hits.addLast(now);
        if (hits.size() >= getConfig().getInt("fast-crystal.max-por-segundo", 3)) {
            crystalPause.put(id, now + getConfig().getLong("fast-crystal.pausa-ms", 1000L));
            hits.clear();
        }

        // Estoura na hora
        e.setCancelled(true);
        Location loc = victim.getLocation();
        victim.getWorld().createExplosion(victim, loc, 6.0f, false, true);
        victim.remove();
    }

    // ------------------------------------------------------------------ fast anchor

    @EventHandler(priority = EventPriority.HIGH)
    public void onAnchor(PlayerInteractEvent e) {
        Block b = e.getClickedBlock();
        if (b == null || b.getType() != Material.RESPAWN_ANCHOR) {
            return;
        }
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND) {
            return;
        }
        Player p = e.getPlayer();
        if (!get(p, Setting.FAST_ANCHOR)) {
            return;
        }
        if (p.getInventory().getItemInMainHand().getType() != Material.GLOWSTONE) {
            return;
        }
        if (b.getWorld().isRespawnAnchorWorks()) {
            return; // no Nether a anchor funciona como spawn, nao explode
        }

        // Anchor ja carregada + glowstone de novo = explode na hora,
        // em vez de colocar a segunda glowstone dentro dela
        RespawnAnchor ra = (RespawnAnchor) b.getBlockData();
        if (ra.getCharges() < 1) {
            return; // primeira glowstone: carrega normalmente
        }

        e.setCancelled(true);
        b.setType(Material.AIR);
        Location c = b.getLocation().add(0.5, 0.5, 0.5);
        b.getWorld().createExplosion(c, 5.0f, true, true, p);
    }
}
