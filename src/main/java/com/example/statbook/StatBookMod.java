package com.example.statbook;

import com.mojang.brigadier.arguments.IntegerArgumentType;
import com.mojang.brigadier.arguments.StringArgumentType;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.SharedSuggestionProvider;
import net.minecraft.commands.arguments.EntityArgument;
import net.minecraft.core.component.DataComponents;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.numbers.BlankFormat;
import net.minecraft.network.chat.numbers.FixedFormat;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.Filterable;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.CustomData;
import net.minecraft.world.item.component.WrittenBookContent;
import net.minecraft.world.scores.DisplaySlot;
import net.minecraft.world.scores.Objective;
import net.minecraft.world.scores.ScoreAccess;
import net.minecraft.world.scores.Scoreboard;
import net.minecraft.world.scores.criteria.ObjectiveCriteria;
import net.neoforged.bus.api.EventPriority;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.common.NeoForge;
import net.neoforged.neoforge.event.RegisterCommandsEvent;
import net.neoforged.neoforge.event.entity.item.ItemTossEvent;
import net.neoforged.neoforge.event.entity.living.LivingDeathEvent;
import net.neoforged.neoforge.event.entity.player.PlayerEvent;
import net.neoforged.neoforge.event.entity.player.PlayerInteractEvent;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

@Mod("statbook")
public class StatBookMod {
    private static final String OWNER = "statbook_owner";
    private static final String OBJECTIVE = "statbook_title";
    private static final int MAX_LEVEL = 1000;

    public StatBookMod() {
        NeoForge.EVENT_BUS.addListener((PlayerEvent.PlayerLoggedInEvent event) -> {
            if (event.getEntity() instanceof ServerPlayer player) {
                checkUnlocks(player);
                refreshTitle(player);
                syncBook(player);
            }
        });

        NeoForge.EVENT_BUS.addListener((PlayerEvent.PlayerRespawnEvent event) -> {
            if (event.getEntity() instanceof ServerPlayer player) {
                refreshTitle(player);
                syncBook(player);
            }
        });

        // Книгу нельзя выбросить: выброшенная исчезает и тут же выдаётся снова
        NeoForge.EVENT_BUS.addListener((ItemTossEvent event) -> {
            if (isStatBook(event.getEntity().getItem())) event.setCanceled(true);
        });

        // При смерти книга не выпадает
        NeoForge.EVENT_BUS.addListener(EventPriority.LOWEST, (LivingDeathEvent event) -> {
            if (event.getEntity() instanceof ServerPlayer player) {
                Inventory inv = player.getInventory();
                for (int i = 0; i < inv.getContainerSize(); i++) {
                    if (isStatBook(inv.getItem(i))) inv.setItem(i, ItemStack.EMPTY);
                }
            }
        });

        NeoForge.EVENT_BUS.addListener((PlayerInteractEvent.RightClickItem event) -> {
            if (event.getEntity() instanceof ServerPlayer player && isStatBook(event.getItemStack())) {
                update(event.getItemStack(), player);
                player.inventoryMenu.broadcastChanges();
            }
        });

        // Раз в секунду: новые титулы и проверка, что книга ровно одна
        NeoForge.EVENT_BUS.addListener((ServerTickEvent.Post event) -> {
            if (event.getServer().getTickCount() % 20 != 0) return;
            for (ServerPlayer player : event.getServer().getPlayerList().getPlayers()) {
                if (!player.isAlive()) continue;
                checkUnlocks(player);
                syncBook(player);
            }
        });

        // Титул в табе
        NeoForge.EVENT_BUS.addListener((PlayerEvent.TabListNameFormat event) -> {
            if (event.getEntity() instanceof ServerPlayer player) {
                Title title = equipped(player);
                if (title != null) {
                    event.setDisplayName(tag(title).append(" ")
                            .append(Component.literal(player.getGameProfile().getName())
                                    .withStyle(ChatFormatting.WHITE)));
                }
            }
        });

        NeoForge.EVENT_BUS.addListener(this::registerCommands);
    }

    private void registerCommands(RegisterCommandsEvent event) {
        event.getDispatcher().register(Commands.literal("stats")
                .then(Commands.literal("add").requires(s -> s.hasPermission(2))
                        .then(Commands.literal("xp")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .then(Commands.argument("amount", IntegerArgumentType.integer(1, 1_000_000))
                                                .executes(ctx -> addXp(ctx.getSource(),
                                                        EntityArgument.getPlayer(ctx, "player"),
                                                        IntegerArgumentType.getInteger(ctx, "amount")))))))
                .then(Commands.literal("set").requires(s -> s.hasPermission(2))
                        .then(Commands.literal("lvl")
                                .then(Commands.argument("player", EntityArgument.player())
                                        .then(Commands.argument("level", IntegerArgumentType.integer(1, MAX_LEVEL))
                                                .executes(ctx -> setLevel(ctx.getSource(),
                                                        EntityArgument.getPlayer(ctx, "player"),
                                                        IntegerArgumentType.getInteger(ctx, "level")))))))
                .then(Commands.literal("title")
                        .then(Commands.argument("id", StringArgumentType.word())
                                .suggests((ctx, builder) -> {
                                    List<String> ids = new ArrayList<>(Arrays.stream(Title.values()).map(t -> t.id).toList());
                                    ids.add("none");
                                    return SharedSuggestionProvider.suggest(ids, builder);
                                })
                                .executes(ctx -> equip(ctx.getSource().getPlayerOrException(),
                                        StringArgumentType.getString(ctx, "id"))))));
    }

    // ---------- Уровень ----------

    // Данные из PlayerPersisted сохраняются после смерти и перезахода
    private static CompoundTag data(ServerPlayer player) {
        CompoundTag root = player.getPersistentData();
        if (!root.contains(Player.PERSISTED_NBT_TAG)) root.put(Player.PERSISTED_NBT_TAG, new CompoundTag());
        return root.getCompound(Player.PERSISTED_NBT_TAG);
    }

    private static int level(ServerPlayer player) {
        return Math.max(1, data(player).getInt("statbook_level"));
    }

    private static int xp(ServerPlayer player) {
        return data(player).getInt("statbook_xp");
    }

    private static int xpNeeded(int level) {
        return level * 20;
    }

    private static int addXp(CommandSourceStack source, ServerPlayer player, int amount) {
        int oldLevel = level(player);
        int level = oldLevel;
        int xp = xp(player) + amount;
        while (level < MAX_LEVEL && xp >= xpNeeded(level)) {
            xp -= xpNeeded(level);
            level++;
        }
        if (level >= MAX_LEVEL) xp = 0;
        data(player).putInt("statbook_level", level);
        data(player).putInt("statbook_xp", xp);
        if (level > oldLevel) {
            player.sendSystemMessage(Component.literal("Новый уровень: " + level).withStyle(ChatFormatting.GREEN));
        }
        syncBook(player);
        source.sendSuccess(() -> Component.literal(player.getGameProfile().getName() + ": +" + amount + " XP"), true);
        return 1;
    }

    private static int setLevel(CommandSourceStack source, ServerPlayer player, int level) {
        data(player).putInt("statbook_level", level);
        data(player).putInt("statbook_xp", 0);
        syncBook(player);
        source.sendSuccess(() -> Component.literal(player.getGameProfile().getName() + ": уровень " + level), true);
        return 1;
    }

    // ---------- Титулы ----------

    private static MutableComponent tag(Title title) {
        return Component.literal("[" + title.label + "]").withStyle(title.color);
    }

    private static Title equipped(ServerPlayer player) {
        return Title.byId(data(player).getString("statbook_title"));
    }

    private static int equip(ServerPlayer player, String id) {
        if (id.equals("none")) {
            data(player).remove("statbook_title");
        } else {
            Title title = Title.byId(id);
            if (title == null || !title.unlocked(player)) {
                player.sendSystemMessage(Component.literal("Этот титул не открыт").withStyle(ChatFormatting.RED));
                return 0;
            }
            data(player).putString("statbook_title", id);
        }
        refreshTitle(player);
        syncBook(player);
        player.sendSystemMessage(Component.literal("Титул обновлён"));
        return 1;
    }

    private static void checkUnlocks(ServerPlayer player) {
        for (Title title : Title.values()) {
            String key = "statbook_seen_" + title.id;
            if (!data(player).getBoolean(key) && title.unlocked(player)) {
                data(player).putBoolean(key, true);
                player.sendSystemMessage(Component.literal("Открыт титул ").append(tag(title)));
            }
        }
    }

    private static void refreshTitle(ServerPlayer player) {
        player.refreshTabListName();

        MinecraftServer server = player.getServer();
        Scoreboard board = server.getScoreboard();
        Objective objective = board.getObjective(OBJECTIVE);
        if (objective == null) {
            objective = board.addObjective(OBJECTIVE, ObjectiveCriteria.DUMMY, Component.empty(),
                    ObjectiveCriteria.RenderType.INTEGER, false, BlankFormat.INSTANCE);
        }
        board.setDisplayObjective(DisplaySlot.BELOW_NAME, objective);

        Title title = equipped(player);
        ScoreAccess score = board.getOrCreatePlayerScore(player, objective);
        score.set(0);
        score.numberFormatOverride(new FixedFormat(title == null ? Component.empty() : tag(title)));
    }

    // ---------- Книга ----------

    private static boolean isStatBook(ItemStack stack) {
        if (!stack.is(Items.WRITTEN_BOOK)) return false;
        CustomData custom = stack.get(DataComponents.CUSTOM_DATA);
        return custom != null && custom.copyTag().hasUUID(OWNER);
    }

    private static boolean isOwnBook(ItemStack stack, ServerPlayer player) {
        return isStatBook(stack)
                && stack.get(DataComponents.CUSTOM_DATA).copyTag().getUUID(OWNER).equals(player.getUUID());
    }

    // Оставляет в инвентаре ровно одну свою книгу, лишние и чужие удаляет
    private static void syncBook(ServerPlayer player) {
        Inventory inv = player.getInventory();
        ItemStack cursor = player.containerMenu.getCarried();
        boolean found = isOwnBook(cursor, player);
        if (found) update(cursor, player);

        for (int i = 0; i < inv.getContainerSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (!isStatBook(stack)) continue;
            if (!found && isOwnBook(stack, player)) {
                found = true;
                stack.setCount(1);
                update(stack, player);
            } else {
                inv.setItem(i, ItemStack.EMPTY);
            }
        }

        if (!found) {
            ItemStack book = new ItemStack(Items.WRITTEN_BOOK);
            CompoundTag owner = new CompoundTag();
            owner.putUUID(OWNER, player.getUUID());
            book.set(DataComponents.CUSTOM_DATA, CustomData.of(owner));
            update(book, player);
            inv.add(book); // если инвентарь полон, попробуем через секунду
        }
    }

    private static MutableComponent button(String text, String command, ChatFormatting color) {
        return Component.literal(text).withStyle(style -> style.withColor(color)
                .withClickEvent(new ClickEvent(ClickEvent.Action.RUN_COMMAND, command)));
    }

    private static void update(ItemStack book, ServerPlayer player) {
        String name = player.getGameProfile().getName();
        int level = level(player);
        Title current = equipped(player);
        List<Filterable<Component>> pages = new ArrayList<>();

        MutableComponent first = Component.literal(name + "\n\n")
                .append("Уровень: " + level + "\n")
                .append("Опыт: " + xp(player) + " / " + xpNeeded(level) + "\n\n")
                .append("Титул: ")
                .append(current == null ? Component.literal("нет") : tag(current));
        if (current != null) {
            first.append("\n\n").append(button("[Снять титул]", "/stats title none", ChatFormatting.BLUE));
        }
        pages.add(Filterable.passThrough(first));

        for (Title title : Title.values()) {
            MutableComponent page = tag(title).append("\n\n");
            for (Title.Need need : title.needs) {
                int kills = Math.min(Title.kills(player, need.mob()), need.count());
                page.append(need.mob().getDescription().copy())
                        .append(": " + kills + " / " + need.count() + "\n");
            }
            page.append("\n");
            if (title == current) {
                page.append(Component.literal("Надет").withStyle(ChatFormatting.DARK_GREEN));
            } else if (title.unlocked(player)) {
                page.append(button("[Надеть]", "/stats title " + title.id, ChatFormatting.BLUE));
            } else {
                page.append(Component.literal("Закрыт").withStyle(ChatFormatting.GRAY));
            }
            pages.add(Filterable.passThrough(page));
        }

        book.set(DataComponents.WRITTEN_BOOK_CONTENT, new WrittenBookContent(
                Filterable.passThrough(name + " Статы"), name, 0, pages, true));
    }
}
