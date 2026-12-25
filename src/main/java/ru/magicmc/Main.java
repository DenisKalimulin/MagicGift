package ru.magicmc;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Input;
import org.bukkit.boss.BossBar;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.SoundCategory;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.ConsoleCommandSender;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerFishEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerItemConsumeEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.inventory.AnvilInventory;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.inventory.view.AnvilView;
import org.bukkit.inventory.MenuType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import ru.magicmc.core.ActivityTracker;
import ru.magicmc.core.ActivitySignalGate;
import ru.magicmc.core.ContactValidator;
import ru.magicmc.core.ParticipationSlot;
import ru.magicmc.core.TicketProgress;
import ru.magicmc.core.WeightedDraw;
import ru.magicmc.storage.JdbcStorage;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.concurrent.CountDownLatch;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.BiConsumer;
import java.util.random.RandomGenerator;

/** Paper plugin entry point and interaction wiring. */
public final class Main extends JavaPlugin implements Listener, CommandExecutor {
    private static final String PREFIX = "&8[&bMagicGift&8] &r";
    private static final LegacyComponentSerializer LEGACY = LegacyComponentSerializer.legacyAmpersand();
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm z", Locale.forLanguageTag("ru-RU"));

    private final Map<UUID, ActivitySession> activitySessions = new HashMap<>();
    private final Map<UUID, Boolean> consent = new HashMap<>();
    private final Map<UUID, Boolean> participationState = new HashMap<>();
    private final Map<UUID, String> pendingContacts = new HashMap<>();
    private final Set<UUID> participantActionsPending = new HashSet<>();
    private final Set<UUID> anvilOpenPending = new HashSet<>();
    private final Set<UUID> editingContacts = new HashSet<>();
    private final Map<UUID, AnvilView> activeAnvils = new HashMap<>();
    private final Set<UUID> sessionLoads = new HashSet<>();
    private final Set<UUID> menuLoads = new HashSet<>();
    private final Map<UUID, Long> lastMenuRequest = new HashMap<>();
    private final Map<String, AdminConfirmation> confirmations = new HashMap<>();
    private final RandomGenerator animationRandom = new java.security.SecureRandom();

    private ExecutorService databaseExecutor;
    private JdbcStorage storage;
    private volatile GiftConfig giftConfig;
    private volatile boolean ready;
    private volatile boolean closing;
    private volatile String startupFailure;
    private volatile JdbcStorage.Raffle currentRaffle;
    private boolean roundActionPending;
    private BukkitTask activityTask;
    private BukkitTask cleanupTask;
    private RaffleAnimator animator;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        try {
            giftConfig = GiftConfig.read(this);
        } catch (RuntimeException e) {
            getLogger().severe("Не удалось прочитать config.yml: " + e.getMessage());
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        databaseExecutor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS, new LinkedBlockingDeque<>(1024), task -> {
            Thread thread = new Thread(task, "MagicGift-Database");
            thread.setDaemon(true);
            return thread;
        }, new ThreadPoolExecutor.AbortPolicy());
        animator = new RaffleAnimator();
        Objects.requireNonNull(getCommand("gift"), "Команда gift не объявлена в plugin.yml").setExecutor(this);
        getServer().getPluginManager().registerEvents(this, this);
        initializeDatabase();
        activityTask = Bukkit.getScheduler().runTaskTimer(this, this::checkpointActivities, 20L, 20L);
        cleanupTask = Bukkit.getScheduler().runTaskTimerAsynchronously(this, this::expireContacts, 20L * 60 * 60, 20L * 60 * 60);
    }

    private void initializeDatabase() {
        databaseExecutor.execute(() -> {
            try {
                storage = new JdbcStorage(getDataFolder().toPath(), giftConfig.databaseSettings());
                storage.initialize();
                storage.recoverClaimedCommands();
                long retention = TimeUnit.DAYS.toMillis(giftConfig.contactRetentionDays());
                storage.expireContacts(System.currentTimeMillis() - retention);
                JdbcStorage.Raffle raffle = storage.getOrCreateCurrent(giftConfig.raffleName(), giftConfig.startsAt(),
                        giftConfig.endsAt(), giftConfig.ticketIntervalMillis(), giftConfig.ticketsPerInterval(), giftConfig.prizes());
                JdbcStorage.DrawState drawing = raffle.status().equals("DRAWING")
                        ? storage.startDraw(raffle.id(), giftConfig.reverseRevealOrder()) : null;
                onMain(() -> {
                    currentRaffle = raffle;
                    ready = true;
                    getLogger().info("MagicGift готов. Текущий раунд: " + raffle.name() + " (" + raffle.status() + ")");
                    if (drawing != null) animator.start(drawing);
                    resumeRevealedRewards();
                    if (raffle.status().equals("OPEN")) for (Player player : Bukkit.getOnlinePlayers()) loadActivitySession(player);
                });
            } catch (Exception e) {
                startupFailure = e.getClass().getSimpleName();
                getLogger().severe("MagicGift не запущен: ошибка инициализации хранилища (" + startupFailure + ")");
                onMain(() -> broadcast(PREFIX + "&cХранилище розыгрыша недоступно. Обратитесь к администрации."));
            }
        });
    }

    @Override
    public void onDisable() {
        closing = true;
        if (activityTask != null) activityTask.cancel();
        if (cleanupTask != null) cleanupTask.cancel();
        if (animator != null) animator.stop();
        closeGiftViews();
        if (databaseExecutor == null) return;
        List<ProgressWrite> progress = ready && currentRaffle != null ? captureProgress() : List.of();
        CountDownLatch flushCompleted = new CountDownLatch(1);
        Runnable finalFlush = () -> {
            try {
                if (storage != null) {
                    for (ProgressWrite write : progress) {
                        try { storage.saveProgress(write.raffleId(), write.uuid(), write.playerName(), write.activeMillis()); }
                        catch (Exception e) { getLogger().warning("Не удалось сохранить прогресс перед выключением (" + e.getClass().getSimpleName() + ")"); }
                    }
                }
            } finally {
                flushCompleted.countDown();
            }
        };
        boolean flushQueued = false;
        try {
            if (databaseExecutor instanceof ThreadPoolExecutor executor
                    && executor.getQueue() instanceof LinkedBlockingDeque<?> rawQueue) {
                @SuppressWarnings("unchecked") LinkedBlockingDeque<Runnable> queue = (LinkedBlockingDeque<Runnable>) rawQueue;
                flushQueued = queue.offerFirst(finalFlush, 5, TimeUnit.SECONDS);
            } else {
                databaseExecutor.execute(finalFlush);
                flushQueued = true;
            }
        } catch (RejectedExecutionException | InterruptedException e) {
            if (e instanceof InterruptedException) Thread.currentThread().interrupt();
            if (!flushQueued) getLogger().severe("Не удалось поставить финальное сохранение MagicGift в очередь БД");
        }
        databaseExecutor.shutdown();
        boolean terminated = false;
        try {
            if (!flushQueued) {
                databaseExecutor.shutdownNow();
                terminated = databaseExecutor.awaitTermination(3, TimeUnit.SECONDS);
            } else {
                terminated = databaseExecutor.awaitTermination(5, TimeUnit.SECONDS);
                if (!terminated) {
                    if (!flushCompleted.await(5, TimeUnit.SECONDS)) {
                        getLogger().severe("Финальное сохранение MagicGift не завершилось за 10 секунд");
                    }
                    databaseExecutor.shutdownNow();
                    terminated = databaseExecutor.awaitTermination(3, TimeUnit.SECONDS);
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            databaseExecutor.shutdownNow();
        }
        if (storage != null) {
            boolean executorStopped = terminated;
            Thread storageCloser = new Thread(() -> {
                try {
                    if (!executorStopped && !databaseExecutor.awaitTermination(30, TimeUnit.SECONDS)) {
                        getLogger().severe("Соединение MagicGift осталось открытым: DB worker не остановился");
                        return;
                    }
                    if (flushCompleted.getCount() > 0) finalFlush.run();
                    storage.close();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    getLogger().warning("Прервано финальное закрытие хранилища MagicGift");
                } catch (Exception e) {
                    getLogger().warning("Не удалось закрыть хранилище MagicGift (" + e.getClass().getSimpleName() + ")");
                }
            }, "MagicGift-Finalize");
            storageCloser.setDaemon(true);
            storageCloser.start();
            try { storageCloser.join(3_000); }
            catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            if (storageCloser.isAlive()) {
                getLogger().warning(flushQueued
                        ? "Финальное сохранение MagicGift продолжается в фоне; сервер не ждёт дольше 3 секунд"
                        : "Закрытие хранилища MagicGift продолжается в фоне после ошибки очереди");
            }
        }
    }

    private <T> void db(java.util.concurrent.Callable<T> operation, BiConsumer<T, Throwable> callback) {
        if (closing || databaseExecutor == null) return;
        try {
            CompletableFuture.supplyAsync(() -> {
                try { storage.ensureConnected(); return operation.call(); }
                catch (Exception e) { if (storage != null) storage.noteFailure(e); throw new CompletionException(e); }
            }, databaseExecutor).whenComplete((result, failure) -> {
                Throwable cause = failure instanceof CompletionException && failure.getCause() != null ? failure.getCause() : failure;
                onMain(() -> { if (!closing) callback.accept(result, cause); });
            });
        } catch (RejectedExecutionException e) {
            onMain(() -> { if (!closing) callback.accept(null, new IllegalStateException("Очередь операций MagicGift заполнена", e)); });
        }
    }

    private void dbRun(java.util.concurrent.Callable<?> operation) {
        db(operation, (result, failure) -> {
            if (failure != null) getLogger().warning("Операция MagicGift не выполнена (" + failure.getClass().getSimpleName() + ")");
        });
    }

    private void onMain(Runnable task) {
        if (closing || !isEnabled()) return;
        Bukkit.getScheduler().runTask(this, task);
    }

    private void expireContacts() {
        if (!ready || closing) return;
        long retention = TimeUnit.DAYS.toMillis(giftConfig.contactRetentionDays());
        db(() -> storage.expireContacts(System.currentTimeMillis() - retention), (expired, error) -> {
            if (error != null || expired == null) return;
            for (UUID uuid : expired) {
                ActivitySession session = activitySessions.remove(uuid);
                if (session != null) session.tracker.pause(System.nanoTime());
                consent.remove(uuid);
                participationState.put(uuid, false);
                Player player = Bukkit.getPlayer(uuid);
                if (player != null) send(player, "&eСрок хранения контакта истёк. Контакт и участие удалены; вы можете зарегистрироваться снова.");
            }
        });
    }

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        if (args.length == 0) {
            if (!(sender instanceof Player player)) {
                send(sender, "&cКоманда /gift доступна игроку в игре.");
                return true;
            }
            openMain(player);
            return true;
        }
        if (!args[0].equalsIgnoreCase("admin")) {
            send(sender, "&7Используйте &f/gift &7или &f/gift admin&7.");
            return true;
        }
        if (args.length < 2) {
            send(sender, "&eКоманды: info, participants, contact, draw, results, reload, reset, delivered, reviewed.");
            return true;
        }
        String action = args[1].toLowerCase(Locale.ROOT);
        switch (action) {
            case "info" -> adminInfo(sender);
            case "participants" -> adminParticipants(sender, args.length > 2 ? parsePage(args[2]) : 1);
            case "contact" -> adminContact(sender, args);
            case "draw" -> adminDraw(sender, args.length > 2 && args[2].equalsIgnoreCase("confirm"));
            case "results" -> adminResults(sender);
            case "reload" -> adminReload(sender);
            case "reset" -> adminReset(sender, args.length > 2 && args[2].equalsIgnoreCase("confirm"));
            case "delivered" -> adminDelivered(sender, args);
            case "reviewed" -> adminReviewed(sender, args);
            default -> send(sender, "&cНеизвестная команда. Используйте &f/gift admin&c.");
        }
        return true;
    }

    private int parsePage(String value) {
        try { return Math.max(1, Integer.parseInt(value)); }
        catch (NumberFormatException ignored) { return 1; }
    }

    private boolean require(CommandSender sender, String permission) {
        if (sender.hasPermission(permission)) return true;
        send(sender, "&cНедостаточно прав (&f" + permission + "&c).");
        return false;
    }

    private boolean requireReady(CommandSender sender) {
        if (ready) return true;
        send(sender, startupFailure == null ? "&eMagicGift ещё загружает хранилище. Попробуйте через несколько секунд." : "&cMagicGift сейчас недоступен.");
        return false;
    }

    private void adminInfo(CommandSender sender) {
        if (!require(sender, "magicgift.admin.info") || !requireReady(sender) || currentRaffle == null) return;
        String id = currentRaffle.id();
        db(() -> storage.getOverview(id, UUID.randomUUID()), (overview, error) -> {
            if (error != null || overview == null) { send(sender, "&cНе удалось получить статистику."); return; }
            send(sender, "&b" + overview.raffle().name() + " &7— статус: &f" + statusLabel(overview.raffle()));
            send(sender, "&7Участников: &f" + overview.participantCount() + "&7, билетов: &f" + overview.totalTickets());
            send(sender, "&7Окончание: &f" + formatDate(overview.raffle().endsAt()));
            send(sender, "&7ID раунда: &f" + overview.raffle().id());
        });
    }

    private void adminParticipants(CommandSender sender, int page) {
        if (!require(sender, "magicgift.admin.participants") || !requireReady(sender) || currentRaffle == null) return;
        String id = currentRaffle.id();
        db(() -> storage.participants(id, page, 10), (participants, error) -> {
            if (error != null) { send(sender, "&cНе удалось получить участников."); return; }
            send(sender, "&bУчастники MagicGift &7— страница " + page + ":");
            if (participants.isEmpty()) { send(sender, "&7На этой странице нет участников."); return; }
            for (JdbcStorage.Participant participant : participants) {
                send(sender, "&f" + participant.name() + " &7— &e" + participant.tickets() + " бил.");
            }
        });
    }

    private void adminContact(CommandSender sender, String[] args) {
        if (!require(sender, "magicgift.admin.contact") || !requireReady(sender) || currentRaffle == null) return;
        if (!(sender instanceof Player)) {
            send(sender, "&cКонтакты можно просматривать только игроку в личном сообщении, не из консоли.");
            return;
        }
        if (args.length < 3) { send(sender, "&eИспользование: /gift admin contact <игрок> [ID раунда]"); return; }
        String id = args.length > 3 ? args[3] : currentRaffle.id();
        db(() -> storage.getContact(id, args[2]), (contact, error) -> {
            if (!(sender instanceof Player recipient) || !recipient.isOnline() || !recipient.hasPermission("magicgift.admin.contact")) return;
            if (error != null) { send(sender, "&cНе удалось получить контакт."); return; }
            if (contact == null) { send(sender, "&7Контакт не найден или удалён игроком."); return; }
            send(sender, "&7Контакт участника &f" + args[2] + "&7: &b" + contact);
        });
    }

    private void adminDraw(CommandSender sender, boolean confirm) {
        if (!require(sender, "magicgift.admin.draw") || !requireReady(sender) || currentRaffle == null) return;
        if (currentRaffle.status().equals("DRAWING")) {
            send(sender, "&eРозыгрыш уже зафиксирован. Продолжаю анимацию сохранённых результатов.");
            animator.resume(currentRaffle.id());
            return;
        }
        if (!currentRaffle.status().equals("OPEN")) { send(sender, "&cТекущий раунд уже завершён. Создайте новый через reset."); return; }
        if (System.currentTimeMillis() < currentRaffle.endsAt()) {
            send(sender, "&cРозыгрыш можно зафиксировать только после " + formatDate(currentRaffle.endsAt()) + ".");
            return;
        }
        if (!confirm) {
            requestConfirmation(sender, "draw", "&eДля фиксации результатов повторите &f/gift admin draw confirm&e в течение 30 секунд.");
            return;
        }
        if (!consumeConfirmation(sender, "draw")) { send(sender, "&cСначала запросите подтверждение командой &f/gift admin draw&c."); return; }
        if (roundActionPending) { send(sender, "&eДругая операция с раундом уже выполняется."); return; }
        roundActionPending = true;
        String id = currentRaffle.id();
        List<ProgressWrite> progress = captureProgress();
        boolean reverseOrder = giftConfig.reverseRevealOrder();
        db(() -> {
            persistBeforeFreeze(progress);
            return storage.startDraw(id, reverseOrder);
        }, (drawState, error) -> {
            roundActionPending = false;
            if (error != null || drawState == null) {
                markProgressDirty(progress);
                send(sender, "&cНе удалось сохранить прогресс и зафиксировать розыгрыш. Повторите после проверки БД.");
                return;
            }
            currentRaffle = drawState.raffle();
            activitySessions.clear();
            send(sender, "&aСостав розыгрыша и победители сохранены. Начинаю рулетку.");
            animator.start(drawState);
        });
    }

    private void adminResults(CommandSender sender) {
        if (!require(sender, "magicgift.admin.results") || !requireReady(sender)) return;
        db(() -> storage.results(50), (results, error) -> {
            if (error != null) { send(sender, "&cНе удалось загрузить историю."); return; }
            if (results.isEmpty()) { send(sender, "&7История победителей пока пуста."); return; }
            send(sender, "&bПоследние результаты MagicGift:");
            String shownRound = null;
            for (JdbcStorage.ResultRow row : results) {
                if (!row.raffleId().equals(shownRound)) {
                    shownRound = row.raffleId();
                    send(sender, "&8ID раунда: &7" + shownRound);
                }
                send(sender, "&7" + row.raffleName() + " — &e" + row.place() + " место: &f" +
                        (row.winnerName() == null ? "без победителя" : row.winnerName()) + " &7(" + row.title() +
                        "; выдача: " + deliveryLabel(row.deliveryState()) + ")");
            }
        });
    }

    private void adminReload(CommandSender sender) {
        if (!require(sender, "magicgift.admin.reload")) return;
        try {
            reloadConfig();
            giftConfig = GiftConfig.read(this);
            send(sender, "&aКонфиг перечитан. Визуальные настройки применены; база и параметры уже созданного раунда требуют перезапуска/нового раунда.");
        } catch (RuntimeException e) {
            send(sender, "&cОшибка config.yml: " + e.getMessage());
        }
    }

    private void adminReset(CommandSender sender, boolean confirm) {
        if (!require(sender, "magicgift.admin.reset") || !requireReady(sender) || currentRaffle == null) return;
        if (currentRaffle.status().equals("DRAWING")) {
            send(sender, "&cНельзя сбросить раунд во время рулетки. Дождитесь завершения объявлений.");
            return;
        }
        if (!confirm) {
            requestConfirmation(sender, "reset", "&cПредыдущий раунд будет архивирован. Повторите &f/gift admin reset confirm&c в течение 30 секунд.");
            return;
        }
        if (!consumeConfirmation(sender, "reset")) { send(sender, "&cСначала запросите подтверждение командой &f/gift admin reset&c."); return; }
        if (roundActionPending) { send(sender, "&eДругая операция с раундом уже выполняется."); return; }
        roundActionPending = true;
        JdbcStorage.Raffle old = currentRaffle;
        List<ProgressWrite> progress = captureProgress();
        db(() -> {
            persistBeforeFreeze(progress);
            return storage.resetRaffle(old.id(), giftConfig.raffleName(), giftConfig.startsAt(), giftConfig.endsAt(),
                    giftConfig.ticketIntervalMillis(), giftConfig.ticketsPerInterval(), giftConfig.prizes());
        }, (raffle, error) -> {
            roundActionPending = false;
            if (error != null || raffle == null) {
                markProgressDirty(progress);
                send(sender, "&cНовый раунд не создан. Открытый раунд с участниками нельзя сбросить; проверьте состояние и БД.");
                return;
            }
            animator.stop();
            closeGiftViews();
            pendingContacts.clear();
            consent.clear();
            participationState.clear();
            currentRaffle = raffle;
            activitySessions.clear();
            send(sender, "&aПредыдущий раунд архивирован. Создан новый: &f" + raffle.name());
        });
    }

    private void adminDelivered(CommandSender sender, String[] args) {
        if (!require(sender, "magicgift.admin.reward") || !requireReady(sender) || currentRaffle == null) return;
        if (args.length < 3) { send(sender, "&eИспользование: /gift admin delivered <место> [ID раунда]"); return; }
        int place;
        try { place = Integer.parseInt(args[2]); }
        catch (NumberFormatException e) { send(sender, "&cМесто должно быть числом."); return; }
        String id = args.length > 3 ? args[3] : currentRaffle.id();
        db(() -> storage.markManualDelivered(id, place), (updated, error) -> {
            if (error != null || !Boolean.TRUE.equals(updated)) { send(sender, "&cРучной приз не найден или уже отмечен."); return; }
            send(sender, "&aВыдача " + place + " места отмечена.");
        });
    }

    private void adminReviewed(CommandSender sender, String[] args) {
        if (!require(sender, "magicgift.admin.reward") || !requireReady(sender) || currentRaffle == null) return;
        if (args.length < 5 || !args[4].equalsIgnoreCase("confirm")) {
            send(sender, "&eПроверьте фактическую выдачу. /gift admin reviewed <место> <номер команды с 1> confirm [ID раунда]");
            return;
        }
        int place;
        int index;
        try { place = Integer.parseInt(args[2]); index = Integer.parseInt(args[3]) - 1; }
        catch (NumberFormatException e) { send(sender, "&cУкажите числовые место и номер команды."); return; }
        if (place < 1 || index < 0) { send(sender, "&cМесто и номер команды должны начинаться с 1."); return; }
        String id = args.length > 5 ? args[5] : currentRaffle.id();
        db(() -> storage.confirmReviewedCommand(id, place, index), (updated, error) -> {
            if (error != null || !Boolean.TRUE.equals(updated)) { send(sender, "&cКоманда не найдена или не требует проверки."); return; }
            send(sender, "&aФактическая выдача отмечена. Проверенная команда не будет исполнена повторно.");
            dispatchPrize(id, place);
        });
    }

    private void requestConfirmation(CommandSender sender, String action, String message) {
        String key = sender.getName().toLowerCase(Locale.ROOT);
        String raffle = currentRaffle == null ? "" : currentRaffle.id();
        confirmations.put(key, new AdminConfirmation(action, raffle, System.nanoTime() + TimeUnit.SECONDS.toNanos(30)));
        send(sender, message);
    }

    private boolean consumeConfirmation(CommandSender sender, String action) {
        String key = sender.getName().toLowerCase(Locale.ROOT);
        AdminConfirmation confirmation = confirmations.remove(key);
        return confirmation != null && confirmation.action().equals(action) && currentRaffle != null
                && confirmation.raffleId().equals(currentRaffle.id()) && System.nanoTime() <= confirmation.expiresAtNanos();
    }

    private void closeGiftViews() {
        for (Player player : Bukkit.getOnlinePlayers()) {
            var view = player.getOpenInventory();
            AnvilView anvil = activeAnvils.remove(player.getUniqueId());
            if (anvil != null) {
                anvil.getTopInventory().clear();
                if (view == anvil) player.closeInventory();
            }
            if (view.getTopInventory().getHolder() instanceof GiftHolder) player.closeInventory();
        }
        editingContacts.clear();
        anvilOpenPending.clear();
        pendingContacts.clear();
    }

    private void openMain(Player player) { openMain(player, false); }
    private void openMainForced(Player player) { openMain(player, true); }

    private void openMain(Player player, boolean forced) {
        if (!requireReady(player) || currentRaffle == null) return;
        UUID uuid = player.getUniqueId();
        long now = System.nanoTime();
        if (menuLoads.contains(uuid)) return;
        long previous = lastMenuRequest.getOrDefault(uuid, Long.MIN_VALUE);
        if (!forced && previous != Long.MIN_VALUE && now - previous < TimeUnit.SECONDS.toNanos(1)) return;
        menuLoads.add(uuid);
        lastMenuRequest.put(uuid, now);
        ActivitySession active = activitySessions.get(uuid);
        if (active != null) persistSnapshot(active, checkpointSession(active, now), true);
        String id = currentRaffle.id();
        db(() -> storage.getOverview(id, uuid), (overview, error) -> {
            menuLoads.remove(uuid);
            if (error != null || overview == null || !player.isOnline()) { if (player.isOnline()) send(player, "&cНе удалось открыть меню розыгрыша."); return; }
            if (currentRaffle == null || !id.equals(currentRaffle.id())) return;
            if (overview.hasContact()) consent.putIfAbsent(uuid, true);
            if (overview.self() != null && !activitySessions.containsKey(uuid)) startActivitySession(player, overview);
            renderMain(player, overview);
        });
    }

    private void renderMain(Player player, JdbcStorage.Overview overview) {
        GiftHolder holder = new GiftHolder(HolderKind.MAIN, player.getUniqueId(), overview.raffle().id());
        Inventory inventory = Bukkit.createInventory(holder, 54, legacy(giftConfig.menuTitle()));
        holder.inventory = inventory;
        fillBackground(inventory);
        setItem(inventory, 4, menuMaterial("raffle", Material.NETHER_STAR), "&b" + overview.raffle().name(),
                List.of("&7Статус: &f" + statusLabel(overview.raffle()), "&7Окончание: &f" + formatDate(overview.raffle().endsAt())));
        List<JdbcStorage.Prize> prizes = overview.prizes().stream().sorted(Comparator.comparingInt(JdbcStorage.Prize::place)).toList();
        int[] prizeSlots = {10, 11, 12, 13, 14, 15, 16};
        if (prizes.size() > prizeSlots.length) send(player, "&eВ GUI отображаются первые 7 призов. Для большего числа призов потребуется расширить меню.");
        for (int i = 0; i < prizes.size() && i < prizeSlots.length; i++) {
            JdbcStorage.Prize prize = prizes.get(i);
            setItem(inventory, prizeSlots[i], material(prize.icon()), "&6" + prize.place() + " место: &f" + prize.title(),
                    List.of("&7" + prize.description(), "&8" + (prize.revealState().equals("REVEALED")
                            ? "Победитель: " + (prize.winnerName() == null ? "нет" : prize.winnerName()) : "Победитель будет объявлен в рулетке.")));
        }
        JdbcStorage.Participant self = overview.self();
        long activeMillis = self == null ? 0 : self.activeMillis();
        long ownTickets = self == null ? 0 : self.tickets();
        ActivitySession session = activitySessions.get(player.getUniqueId());
        if (session != null) {
            ActivityTracker.Snapshot snapshot = checkpointSession(session, System.nanoTime());
            activeMillis = snapshot.activeMillis();
            ownTickets = snapshot.tickets();
        }
        long interval = overview.raffle().intervalMillis();
        TicketProgress progress = TicketProgress.calculate(activeMillis, interval, overview.raffle().ticketsPerInterval());
        long totalTickets = overview.totalTickets();
        if (self != null && ownTickets > self.tickets()) totalTickets += ownTickets - self.tickets();
        setItem(inventory, 20, menuMaterial("tickets", Material.SNOWBALL), "&bВаши билеты: &f" + ownTickets,
                List.of("&7Накоплено активного времени: &f" + duration(activeMillis), "&7Билеты виртуальные и привязаны к UUID."));
        setItem(inventory, 22, menuMaterial("participants", Material.PLAYER_HEAD), "&bУчастники и билеты",
                List.of("&7Участников: &f" + overview.participantCount(), "&7Всего билетов: &f" + totalTickets));
        String chance = overview.raffle().status().equals("OPEN")
                ? (totalTickets > 0 ? String.format(Locale.ROOT, "%.2f%%", ownTickets * 100.0 / totalTickets) : "нет билетов")
                : "результаты зафиксированы";
        List<String> chanceLore = overview.raffle().status().equals("OPEN")
                ? List.of("&7Расчёт: ваши билеты / билеты участников", "&7Шанс на первое место при текущих билетах.")
                : List.of("&7Победители уже зафиксированы.");
        setItem(inventory, 24, menuMaterial("chance", Material.FIREWORK_ROCKET), "&dШанс на 1 место: &f" + chance,
                chanceLore);
        int percent = interval <= 0 ? 0 : (int) Math.min(100, progress.remainderMillis() * 100.0 / interval);
        setItem(inventory, 28, menuMaterial("progress", Material.CLOCK), "&eДо следующего билета",
                List.of("&7Осталось активной игры: &f" + duration(progress.millisUntilNext()), "&7Прогресс: &f" + percent + "%"));
        setItem(inventory, 30, menuMaterial("end-date", Material.CLOCK), "&eОкончание розыгрыша",
                List.of("&f" + formatDate(overview.raffle().endsAt())));
        boolean consentGiven = consent.getOrDefault(player.getUniqueId(), overview.hasContact());
        setItem(inventory, 38, menuMaterial("contact", Material.WRITABLE_BOOK), "&bКонтакт Telegram / VK",
                List.of(overview.hasContact() ? "&aКонтакт сохранён" : "&7Контакт не задан", "&7Нажмите, чтобы ввести или изменить его через наковальню."));
        setItem(inventory, 40, menuMaterial(consentGiven ? "consent-yes" : "consent-no", consentGiven ? Material.LIME_DYE : Material.GRAY_DYE),
                consentGiven ? "&aСогласие на обработку контакта: да" : "&cСогласие на обработку контакта: нет",
                List.of("&7Контакт нужен для связи с победителем.", "&7Хранится до " + giftConfig.contactRetentionDays() + " дней.", "&7Отзыв согласия удалит контакт и участие, пока раунд открыт.", "&eНажмите, чтобы изменить согласие."));
        participationState.put(player.getUniqueId(), self != null);
        holder.participationSlot = ParticipationSlot.select(self != null, overview.raffle().status().equals("OPEN"),
                registrationOpen(overview.raffle()));
        switch (holder.participationSlot) {
            case JOIN -> setItem(inventory, 42, menuMaterial("join", Material.EMERALD), "&aУчаствовать в розыгрыше",
                    List.of(overview.hasContact() ? "&7Нажмите, чтобы зарегистрироваться." : "&cСначала сохраните контакт."));
            case REGISTRATION_CLOSED -> setItem(inventory, 42, menuMaterial("closed", Material.BARRIER), "&7Регистрация закрыта",
                    List.of("&7Новый участник уже не может присоединиться."));
            case PARTICIPATING -> setItem(inventory, 42, menuMaterial("participating", Material.EMERALD), "&aВы участвуете в розыгрыше",
                    List.of("&7Играйте и получайте билеты."));
            case DELETE_CONTACT -> setItem(inventory, 42, menuMaterial("closed", Material.BARRIER), "&cУдалить контакт",
                    List.of("&7Сохранённый результат не изменится; контакт будет удалён."));
        }
        setItem(inventory, 49, menuMaterial("refresh", Material.SUNFLOWER), "&eОбновить меню", List.of("&7Получить актуальные данные"));
        player.openInventory(inventory);
    }

    private void fillBackground(Inventory inventory) {
        Material pane = material(giftConfig.backgroundMaterial());
        for (int i = 0; i < inventory.getSize(); i++) setItem(inventory, i, pane, " ", List.of());
    }

    private Material menuMaterial(String key, Material fallback) {
        String configured = giftConfig.menuIcons().get(key);
        Material value = configured == null ? null : Material.matchMaterial(configured);
        return value == null ? fallback : value;
    }

    private void openContactAnvil(Player player) {
        if (activeAnvils.containsKey(player.getUniqueId())) return;
        if (!consent.getOrDefault(player.getUniqueId(), false)) {
            send(player, "&eСначала подтвердите согласие в меню MagicGift.");
            return;
        }
        AnvilView view = MenuType.ANVIL.create(player, legacy("&bВведите контакт Telegram или VK"));
        AnvilInventory top = view.getTopInventory();
        top.setItem(0, new ItemStack(Material.PAPER));
        editingContacts.add(player.getUniqueId());
        activeAnvils.put(player.getUniqueId(), view);
        player.openInventory(view);
    }

    private void openContactConfirmation(Player player, String contact) {
        if (currentRaffle == null || roundActionPending) return;
        pendingContacts.put(player.getUniqueId(), contact);
        GiftHolder holder = new GiftHolder(HolderKind.CONTACT_CONFIRM, player.getUniqueId(), currentRaffle.id());
        Inventory inventory = Bukkit.createInventory(holder, 27, legacy("&5Подтверждение контакта"));
        holder.inventory = inventory;
        fillBackground(inventory);
        setItem(inventory, 11, Material.LIME_DYE, "&aСохранить контакт",
                List.of("&7Сохранить: &f" + contact, "&7Только вы и уполномоченные администраторы увидят его."));
        setItem(inventory, 15, Material.RED_DYE, "&cОтмена", List.of("&7Вернуться в меню без сохранения."));
        player.openInventory(inventory);
    }

    private void handleMainClick(Player player, int slot, GiftHolder holder) {
        if (roundActionPending) { send(player, "&eРаунд фиксируется. Попробуйте через несколько секунд."); return; }
        UUID uuid = player.getUniqueId();
        if (slot == 38) {
            if (!anvilOpenPending.add(uuid)) return;
            Inventory source = player.getOpenInventory().getTopInventory();
            Bukkit.getScheduler().runTask(this, () -> {
                anvilOpenPending.remove(uuid);
                if (player.isOnline() && player.getOpenInventory().getTopInventory() == source) openContactAnvil(player);
            });
            return;
        }
        if (slot == 40) {
            boolean newConsent = !consent.getOrDefault(uuid, false);
            if (newConsent) {
                consent.put(uuid, true);
                Bukkit.getScheduler().runTask(this, () -> { if (player.isOnline()) openMainForced(player); });
                return;
            }
            if (!participantActionsPending.add(uuid)) return;
            consent.remove(uuid);
            boolean wasParticipating = participationState.getOrDefault(uuid, activitySessions.containsKey(uuid));
            ActivitySession previousSession = activitySessions.remove(uuid);
            if (previousSession != null) pauseSession(previousSession, System.nanoTime());
            participationState.put(uuid, false);
            if (!ready || currentRaffle == null) {
                participantActionsPending.remove(uuid);
                openMainForced(player);
                return;
            }
            String id = currentRaffle.id();
            db(() -> storage.withdraw(id, uuid), (result, error) -> {
                participantActionsPending.remove(uuid);
                if (!player.isOnline() || currentRaffle == null || !id.equals(currentRaffle.id())) return;
                if (error != null) {
                    consent.put(uuid, true);
                    participationState.put(uuid, wasParticipating);
                    if (previousSession != null && player.isOnline()) {
                        previousSession.finalizing = false;
                        previousSession.signalGate.reset(position(player.getLocation()));
                        activitySessions.put(uuid, previousSession);
                    }
                    send(player, "&cНе удалось отозвать согласие.");
                } else {
                    send(player, "&eСогласие отозвано; контакт и участие удалены, если раунд ещё открыт.");
                }
                openMainForced(player);
            });
            return;
        }
        if (slot == 42) {
            if (!ready || currentRaffle == null) return;
            boolean participating = participationState.getOrDefault(uuid, activitySessions.containsKey(uuid));
            ParticipationSlot currentSlot = ParticipationSlot.select(participating, currentRaffle.status().equals("OPEN"),
                    registrationOpen(currentRaffle));
            // Do not turn a status icon from a stale menu into a delete action.
            if (!holder.participationSlot.canClick(currentSlot)) return;
            if (!participantActionsPending.add(uuid)) return;
            String id = currentRaffle.id();
            if (participating) {
                ActivitySession previousSession = activitySessions.remove(uuid);
                if (previousSession != null) pauseSession(previousSession, System.nanoTime());
                db(() -> storage.withdraw(id, uuid), (result, error) -> {
                    participantActionsPending.remove(uuid);
                    if (!player.isOnline() || currentRaffle == null || !id.equals(currentRaffle.id())) return;
                    if (error != null) {
                        if (previousSession != null && player.isOnline()) {
                            previousSession.finalizing = false;
                            previousSession.signalGate.reset(position(player.getLocation()));
                            activitySessions.put(uuid, previousSession);
                        }
                        send(player, "&cНе удалось удалить участие.");
                    }
                    else {
                        participationState.put(uuid, result == JdbcStorage.WithdrawResult.CONTACT_REMOVED);
                        consent.remove(uuid);
                        send(player, result == JdbcStorage.WithdrawResult.CONTACT_REMOVED
                                ? "&eКонтакт удалён. Уже зафиксированный результат раунда сохранён."
                                : "&eВы больше не участвуете; билеты и контакт удалены.");
                    }
                    openMainForced(player);
                });
            } else if (consent.getOrDefault(uuid, false)) {
                if (!registrationOpen(currentRaffle)) { participantActionsPending.remove(uuid); send(player, "&cРегистрация закрыта."); return; }
                String playerName = player.getName();
                db(() -> {
                    boolean registered = storage.register(id, uuid, playerName);
                    return registered ? storage.getOverview(id, uuid) : null;
                }, (overview, error) -> {
                    participantActionsPending.remove(uuid);
                    if (!player.isOnline() || currentRaffle == null || !id.equals(currentRaffle.id())) return;
                    if (error != null || overview == null || overview.self() == null) {
                        send(player, "&cДля участия нужен подтверждённый контакт и открытый раунд.");
                    } else {
                        participationState.put(uuid, true);
                        startActivitySession(player, overview);
                        send(player, "&aВы зарегистрированы. Активное время начнёт копиться с игровых действий.");
                    }
                    openMainForced(player);
                });
            } else {
                participantActionsPending.remove(uuid);
                send(player, "&eСначала сохраните контакт и подтвердите согласие.");
            }
            return;
        }
        if (slot == 49) Bukkit.getScheduler().runTask(this, () -> { if (player.isOnline()) openMain(player); });
    }

    private void checkpointActivities() {
        if (!ready || currentRaffle == null || !currentRaffle.status().equals("OPEN") || roundActionPending) return;
        long now = System.nanoTime();
        if (System.currentTimeMillis() >= currentRaffle.endsAt()) {
            for (ActivitySession session : new ArrayList<>(activitySessions.values())) {
                if (!session.finalizing) {
                    persistFinalSnapshot(session, pauseSession(session, now));
                }
            }
            return;
        }
        for (ActivitySession session : new ArrayList<>(activitySessions.values())) {
            Player player = Bukkit.getPlayer(session.uuid);
            if (player == null || !player.isOnline()) {
                if (session.pendingWrites == 0 && !session.finalizing) {
                    if (session.dirty) persistFinalSnapshot(session, checkpointSession(session, now));
                    else activitySessions.remove(session.uuid, session);
                }
                continue;
            }
            if (session.dirty && session.pendingWrites == 0) {
                persistSnapshot(session, checkpointSession(session, now), true);
                continue;
            }
            if (!worldAllowed(player)) {
                if (!session.paused) {
                    session.paused = true;
                    persistSnapshot(session, pauseSession(session, now), true);
                }
                continue;
            }
            ActivityTracker.Snapshot snapshot = checkpointSession(session, now);
            if (snapshot.activeMillis() - session.lastScheduledMillis >= TimeUnit.SECONDS.toMillis(giftConfig.checkpointSeconds())
                    || snapshot.tickets() > session.lastScheduledTickets) {
                persistSnapshot(session, snapshot, false);
            }
        }
    }

    private ActivityTracker.Snapshot checkpointSession(ActivitySession session, long nowNanos) {
        if (currentRaffle == null || !session.raffleId.equals(currentRaffle.id())) return session.tracker.checkpoint(nowNanos);
        long wallNow = System.currentTimeMillis();
        if (wallNow < currentRaffle.endsAt()) return session.tracker.checkpoint(nowNanos);
        long afterEndMillis = Math.max(0, wallNow - currentRaffle.endsAt());
        long deadlineNanos = nowNanos - TimeUnit.MILLISECONDS.toNanos(afterEndMillis);
        return session.tracker.pause(deadlineNanos);
    }

    private ActivityTracker.Snapshot pauseSession(ActivitySession session, long nowNanos) {
        if (currentRaffle != null && session.raffleId.equals(currentRaffle.id())
                && System.currentTimeMillis() >= currentRaffle.endsAt()) return checkpointSession(session, nowNanos);
        return session.tracker.pause(nowNanos);
    }

    private List<ProgressWrite> captureProgress() {
        long now = System.nanoTime();
        List<ProgressWrite> result = new ArrayList<>();
        for (ActivitySession session : activitySessions.values()) {
            result.add(new ProgressWrite(session.raffleId, session.uuid, session.playerName,
                    checkpointSession(session, now).activeMillis()));
        }
        return List.copyOf(result);
    }

    private void persistBeforeFreeze(List<ProgressWrite> progress) throws Exception {
        for (ProgressWrite write : progress) {
            if (!storage.saveProgress(write.raffleId(), write.uuid(), write.playerName(), write.activeMillis())) {
                throw new IllegalStateException("Не удалось сохранить прогресс участника перед фиксацией раунда");
            }
        }
    }

    private void markProgressDirty(List<ProgressWrite> progress) {
        for (ProgressWrite write : progress) {
            ActivitySession session = activitySessions.get(write.uuid());
            if (session != null && session.raffleId.equals(write.raffleId())) session.dirty = true;
        }
    }

    private void persistSnapshot(ActivitySession session, ActivityTracker.Snapshot snapshot, boolean force) {
        persistSnapshot(session, snapshot, force, false);
    }

    private void persistFinalSnapshot(ActivitySession session, ActivityTracker.Snapshot snapshot) {
        session.finalizing = true;
        session.finalizingWriteSucceeded = false;
        persistSnapshot(session, snapshot, true, true);
    }

    private void persistSnapshot(ActivitySession session, ActivityTracker.Snapshot snapshot, boolean force, boolean finalizingWrite) {
        if (currentRaffle == null || !session.raffleId.equals(currentRaffle.id())) return;
        if (!force && snapshot.activeMillis() <= session.lastScheduledMillis) return;
        long writeId = ++session.writeSequence;
        if (finalizingWrite) {
            session.finalizingWriteId = writeId;
            session.finalizingWriteSucceeded = false;
        }
        session.lastScheduledMillis = Math.max(session.lastScheduledMillis, snapshot.activeMillis());
        session.lastScheduledTickets = Math.max(session.lastScheduledTickets, snapshot.tickets());
        session.dirty = true;
        session.pendingWrites++;
        String raffleId = session.raffleId;
        db(() -> storage.saveProgress(raffleId, session.uuid, session.playerName, snapshot.activeMillis()), (saved, error) -> {
            session.pendingWrites = Math.max(0, session.pendingWrites - 1);
            if (error != null || !Boolean.TRUE.equals(saved)) {
                session.dirty = session.lastPersistedMillis < session.lastScheduledMillis
                        || session.lastPersistedTickets < session.lastScheduledTickets;
                if (writeId == session.finalizingWriteId) {
                    session.finalizingWriteId = 0;
                    session.finalizingWriteSucceeded = false;
                    session.finalizing = false;
                }
            } else {
                session.lastPersistedMillis = Math.max(session.lastPersistedMillis, snapshot.activeMillis());
                session.lastPersistedTickets = Math.max(session.lastPersistedTickets, snapshot.tickets());
                session.dirty = session.lastPersistedMillis < session.lastScheduledMillis
                        || session.lastPersistedTickets < session.lastScheduledTickets;
                long newTickets = Math.max(0, snapshot.tickets() - session.lastNotifiedTickets);
                session.lastNotifiedTickets = Math.max(session.lastNotifiedTickets, snapshot.tickets());
                Player player = Bukkit.getPlayer(session.uuid);
                if (player != null && newTickets > 0) {
                    send(player, "&aВы получили новогодний билет! &7Всего: &f" + snapshot.tickets());
                    player.playSound(player.getLocation(), giftConfig.rouletteSound(), SoundCategory.MASTER, 0.65f, 1.35f, animationRandom.nextLong());
                }
                if (writeId == session.finalizingWriteId) session.finalizingWriteSucceeded = true;
            }
            if (session.finalizing && session.finalizingWriteSucceeded && session.pendingWrites == 0 && !session.dirty) {
                Player player = Bukkit.getPlayer(session.uuid);
                if (player == null || currentRaffle == null || !session.raffleId.equals(currentRaffle.id())
                        || System.currentTimeMillis() >= currentRaffle.endsAt()) {
                    activitySessions.remove(session.uuid, session);
                }
                session.finalizing = false;
                session.finalizingWriteId = 0;
                session.finalizingWriteSucceeded = false;
            }
        });
    }

    private void startActivitySession(Player player, JdbcStorage.Overview overview) {
        if (overview.self() == null || !player.isOnline() || currentRaffle == null || !currentRaffle.id().equals(overview.raffle().id())
                || !registrationOpen(currentRaffle) || !worldAllowed(player) || activitySessions.containsKey(player.getUniqueId())) return;
        long interval = overview.raffle().intervalMillis();
        ActivitySession session = new ActivitySession(overview.raffle().id(), player.getUniqueId(), player.getName(),
                new ActivityTracker(overview.self().activeMillis(), giftConfig.afkTimeoutMillis(), interval,
                        overview.raffle().ticketsPerInterval()),
                new ActivitySignalGate(giftConfig.movementMinDistance(), TimeUnit.SECONDS.toMillis(giftConfig.movementCooldownSeconds()),
                        TimeUnit.SECONDS.toMillis(giftConfig.actionCooldownSeconds()),
                        giftConfig.afkTimeoutMillis() > Long.MAX_VALUE / 2 ? Long.MAX_VALUE : giftConfig.afkTimeoutMillis() * 2,
                        TimeUnit.SECONDS.toMillis(giftConfig.stationaryCombatLimitSeconds()), giftConfig.stationaryCombatResetDistance(),
                        position(player.getLocation())),
                overview.self().activeMillis(), overview.self().tickets());
        activitySessions.put(player.getUniqueId(), session);
        participationState.put(player.getUniqueId(), true);
    }

    private void loadActivitySession(Player player) {
        if (!ready || currentRaffle == null || !currentRaffle.status().equals("OPEN")) return;
        UUID uuid = player.getUniqueId();
        ActivitySession existing = activitySessions.get(uuid);
        if (existing != null && !existing.raffleId.equals(currentRaffle.id())) {
            activitySessions.remove(uuid, existing);
            existing = null;
        }
        if (existing != null && worldAllowed(player)) {
            existing.signalGate.reset(position(player.getLocation()));
            existing.finalizing = false;
            existing.finalizingWriteId = 0;
            existing.finalizingWriteSucceeded = false;
        }
        if (!sessionLoads.add(uuid)) return;
        String raffleId = currentRaffle.id();
        db(() -> storage.getOverview(raffleId, uuid), (overview, error) -> {
            sessionLoads.remove(uuid);
            if (error != null || overview == null || !player.isOnline() || currentRaffle == null
                    || !currentRaffle.id().equals(raffleId) || !currentRaffle.status().equals("OPEN")) return;
            if (overview.hasContact()) consent.put(uuid, true);
            else consent.remove(uuid);
            participationState.put(uuid, overview.self() != null);
            if (overview.self() != null && !activitySessions.containsKey(uuid)) startActivitySession(player, overview);
            else if (overview.self() == null) activitySessions.remove(uuid);
        });
    }

    private boolean canSignal(Player player) {
        if (!ready || roundActionPending || currentRaffle == null || !currentRaffle.status().equals("OPEN") || !worldAllowed(player)) return false;
        long wallNow = System.currentTimeMillis();
        return wallNow >= currentRaffle.startsAt() && wallNow < currentRaffle.endsAt();
    }

    private boolean signal(Player player, Signal signal) {
        if (!canSignal(player)) return false;
        long now = System.nanoTime();
        ActivitySession session = activitySessions.get(player.getUniqueId());
        if (session == null) return false;
        session.paused = false;
        session.tracker.signal(now);
        return true;
    }

    private ActivitySignalGate.Position position(org.bukkit.Location location) {
        return new ActivitySignalGate.Position(location.getWorld().getName().toLowerCase(Locale.ROOT),
                location.getX(), location.getY(), location.getZ());
    }

    private void signalAction(Player player, Signal signal, ActivitySignalGate.Action action, String target) {
        if (!canSignal(player)) return;
        ActivitySession session = activitySessions.get(player.getUniqueId());
        if (session != null && session.signalGate.acceptAction(action, System.nanoTime(), target)) signal(player, signal);
    }

    private String blockKey(org.bukkit.block.Block block) {
        return block.getWorld().getName() + ":" + block.getX() + "," + block.getY() + "," + block.getZ();
    }

    private boolean worldAllowed(Player player) {
        return giftConfig.allowedWorlds().isEmpty() || giftConfig.allowedWorlds().contains(player.getWorld().getName().toLowerCase(Locale.ROOT));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent event) {
        if (event.getTo() == null || event.getFrom().getWorld() != event.getTo().getWorld()) return;
        Player player = event.getPlayer();
        ActivitySession session = activitySessions.get(player.getUniqueId());
        if (session == null) return;
        double step = event.getFrom().distanceSquared(event.getTo());
        if (step > 64) {
            session.signalGate.reset(position(event.getTo()));
            return;
        }
        Input input = player.getCurrentInput();
        if (!input.isForward() && !input.isBackward() && !input.isLeft() && !input.isRight() && !input.isJump()) {
            // Passive transport (water, knockback, vehicles without input) is not activity.
            // Don't reset reversal history on a camera-only packet.
            if (step > 0) session.signalGate.reanchor(position(event.getTo()));
            return;
        }
        if (canSignal(player) && session.signalGate.acceptMovement(position(event.getTo()), System.nanoTime())) signal(player, Signal.MOVE);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent event) { signalAction(event.getPlayer(), Signal.BLOCK, ActivitySignalGate.Action.BLOCK, blockKey(event.getBlock())); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent event) { signalAction(event.getPlayer(), Signal.BLOCK, ActivitySignalGate.Action.BLOCK, blockKey(event.getBlockPlaced())); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onInteract(PlayerInteractEvent event) {
        // A missed attack or click on a block is not productive activity. Actual
        // damage and block breaks have their own handlers and anti-farm checks.
        if (event.getAction() == Action.LEFT_CLICK_AIR || event.getAction() == Action.LEFT_CLICK_BLOCK) return;
        if (event.getClickedBlock() != null || (event.getItem() != null && event.getItem().getType() != Material.AIR)) {
            String target = event.getClickedBlock() != null ? blockKey(event.getClickedBlock()) : "item:" + event.getItem().getType() + ":" + event.getAction();
            signalAction(event.getPlayer(), Signal.INTERACT, ActivitySignalGate.Action.INTERACTION, target);
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onEntityInteract(PlayerInteractEntityEvent event) { signalAction(event.getPlayer(), Signal.INTERACT, ActivitySignalGate.Action.INTERACTION, "entity:" + event.getRightClicked().getUniqueId()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onConsume(PlayerItemConsumeEvent event) { signalAction(event.getPlayer(), Signal.INTERACT, ActivitySignalGate.Action.INTERACTION, "consume:" + event.getItem().getType()); }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFish(PlayerFishEvent event) {
        // BITE/LURED are server-side progress, not player actions. A real catch is productive even at the same spot.
        switch (event.getState()) {
            case CAUGHT_FISH, CAUGHT_ENTITY -> signalAction(event.getPlayer(), Signal.INTERACT, ActivitySignalGate.Action.INTERACTION,
                    "catch:" + event.getHook().getUniqueId());
            case FISHING, REEL_IN, FAILED_ATTEMPT, IN_GROUND -> signalAction(event.getPlayer(), Signal.INTERACT,
                    ActivitySignalGate.Action.INTERACTION, "fish:" + blockKey(event.getHook().getLocation().getBlock()));
            default -> { }
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCraft(CraftItemEvent event) {
        if (event.getWhoClicked() instanceof Player player) signalAction(player, Signal.INTERACT, ActivitySignalGate.Action.INTERACTION, "craft:" + event.getRecipe().getResult().getType());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onDamage(EntityDamageByEntityEvent event) {
        Player attacker = null;
        if (event.getDamager() instanceof Player player) attacker = player;
        else if (event.getDamager() instanceof Projectile projectile && projectile.getShooter() instanceof Player player) attacker = player;
        if (attacker != null) signalAction(attacker, Signal.COMBAT, ActivitySignalGate.Action.COMBAT,
                "target:" + event.getEntity().getUniqueId());
    }

    @EventHandler
    public void onWorldChange(PlayerChangedWorldEvent event) {
        Player player = event.getPlayer();
        ActivitySession session = activitySessions.get(player.getUniqueId());
        if (session != null) {
            session.signalGate.reset(position(player.getLocation()));
            if (!worldAllowed(player)) {
                session.paused = true;
                persistSnapshot(session, pauseSession(session, System.nanoTime()), true);
            }
        } else if (worldAllowed(player)) loadActivitySession(player);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        Player player = event.getPlayer();
        if (animator != null) animator.addAudience(player);
        if (ready && currentRaffle != null && currentRaffle.status().equals("OPEN")) loadActivitySession(player);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        ActivitySession session = activitySessions.get(uuid);
        if (session != null && ready && currentRaffle != null && currentRaffle.status().equals("OPEN")) {
            persistFinalSnapshot(session, pauseSession(session, System.nanoTime()));
        }
        consent.remove(uuid);
        participationState.remove(uuid);
        pendingContacts.remove(uuid);
        editingContacts.remove(uuid);
        participantActionsPending.remove(uuid);
        anvilOpenPending.remove(uuid);
        AnvilView anvil = activeAnvils.remove(uuid);
        if (anvil != null) anvil.getTopInventory().clear();
        sessionLoads.remove(uuid);
        menuLoads.remove(uuid);
        lastMenuRequest.remove(uuid);
    }

    @EventHandler
    public void onInventoryClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        UUID uuid = player.getUniqueId();
        if (activeAnvils.get(uuid) == event.getView() && event.getView() instanceof AnvilView anvil) {
            event.setCancelled(true);
            if (event.getRawSlot() == 2 && event.getCurrentItem() != null && event.getCurrentItem().getType() != Material.AIR) {
                String normalized = ContactValidator.normalize(anvil.getRenameText());
                if (normalized == null) {
                    send(player, "&cФормат не распознан. Используйте @telegram, t.me/имя или vk.com/имя.");
                } else {
                    Bukkit.getScheduler().runTask(this, () -> {
                        if (activeAnvils.remove(uuid, anvil)) {
                            editingContacts.remove(uuid);
                            anvil.getTopInventory().clear();
                            if (player.isOnline()) openContactConfirmation(player, normalized);
                        }
                    });
                }
            }
            return;
        }
        if (!(event.getView().getTopInventory().getHolder() instanceof GiftHolder holder)) return;
        event.setCancelled(true);
        if (!holder.owner.equals(uuid) || currentRaffle == null || !holder.raffleId.equals(currentRaffle.id()) || event.getRawSlot() < 0 || event.getRawSlot() >= event.getView().getTopInventory().getSize()) return;
        if (holder.kind == HolderKind.MAIN) handleMainClick(player, event.getRawSlot(), holder);
        else if (holder.kind == HolderKind.CONTACT_CONFIRM) {
            if (event.getRawSlot() == 11) savePendingContact(player);
            else if (event.getRawSlot() == 15) {
                pendingContacts.remove(uuid);
                Bukkit.getScheduler().runTask(this, () -> { if (player.isOnline()) openMainForced(player); });
            }
        }
    }

    @EventHandler
    public void onInventoryDrag(InventoryDragEvent event) {
        if (event.getWhoClicked() instanceof Player player && (editingContacts.contains(player.getUniqueId())
                || event.getView().getTopInventory().getHolder() instanceof GiftHolder)) event.setCancelled(true);
    }

    @EventHandler
    public void onInventoryClose(InventoryCloseEvent event) {
        if (event.getPlayer() instanceof Player player && event.getView() instanceof AnvilView anvil) {
            UUID uuid = player.getUniqueId();
            if (activeAnvils.get(uuid) != anvil) return;
            anvil.getTopInventory().clear();
            activeAnvils.remove(uuid);
            editingContacts.remove(uuid);
        }
    }

    private void savePendingContact(Player player) {
        UUID uuid = player.getUniqueId();
        if (roundActionPending) { send(player, "&eРаунд фиксируется, попробуйте позже."); return; }
        String value = pendingContacts.remove(uuid);
        if (value == null || currentRaffle == null || !ready) { send(player, "&cКонтакт не найден, введите его повторно."); return; }
        if (!consent.getOrDefault(uuid, false)) { send(player, "&cПеред сохранением нужно дать согласие в меню."); openMainForced(player); return; }
        String id = currentRaffle.id();
        String playerName = player.getName();
        db(() -> { storage.saveContact(id, uuid, playerName, value); return storage.getOverview(id, uuid); }, (overview, error) -> {
            if (!player.isOnline() || currentRaffle == null || !id.equals(currentRaffle.id())) return;
            if (error != null || overview == null) send(player, "&cНе удалось сохранить контакт.");
            else send(player, "&aКонтакт сохранён. Участие можно включить в меню.");
            if (player.isOnline()) openMainForced(player);
        });
    }

    private void resumeRevealedRewards() {
        db(() -> storage.pendingRevealedRewards(), (rewards, error) -> {
            if (error != null || rewards == null) {
                notifyAdmins("&cMagicGift: не удалось проверить ожидающие автоматические награды. Проверьте БД и /gift admin results.");
                return;
            }
            for (JdbcStorage.RewardRef reward : rewards) dispatchPrize(reward.raffleId(), reward.place());
        });
    }

    private void dispatchPrize(String raffleId, int place) {
        db(() -> storage.claimNextCommand(raffleId, place), (claim, error) -> {
            if (error != null) {
                notifyAdmins("&cMagicGift: не удалось проверить автоматическую выдачу " + place + " места. Проверьте БД и /gift admin results.");
                return;
            }
            if (claim == null) return;
            String command = claim.command().replace("{player}", claim.winnerName()).replace("{uuid}", claim.winnerUuid()).trim();
            boolean valid = !command.isBlank() && !command.contains("\n") && !command.contains("\r");
            if (command.startsWith("/")) command = command.substring(1);
            boolean sent = false;
            try {
                if (valid) sent = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
            } catch (RuntimeException e) {
                getLogger().warning("Команда выдачи MagicGift завершилась исключением (" + e.getClass().getSimpleName() + ")");
            }
            boolean dispatched = sent;
            db(() -> { storage.finishCommand(claim, dispatched); return null; }, (ignored, finishError) -> {
                if (finishError != null || !dispatched) {
                    notifyAdmins("&cMagicGift: автоматическая выдача " + place + " места требует проверки в /gift admin results.");
                    return;
                }
                dispatchPrize(raffleId, place);
            });
        });
    }

    private void notifyAdmins(String message) {
        for (Player player : Bukkit.getOnlinePlayers()) if (player.hasPermission("magicgift.admin.reward")) send(player, message);
        getLogger().warning(ChatColor.stripColor(ChatColor.translateAlternateColorCodes('&', message)));
    }

    private void send(CommandSender sender, String message) { sender.sendMessage(legacy(PREFIX + message)); }
    private Component legacy(String text) { return LEGACY.deserialize(text); }
    private void broadcast(String text) { Bukkit.broadcastMessage(ChatColor.translateAlternateColorCodes('&', text)); }

    private Material material(String value) {
        Material material = value == null ? null : Material.matchMaterial(value);
        return material == null ? Material.PAPER : material;
    }

    private void setItem(Inventory inventory, int slot, Material material, String title, List<String> lore) {
        ItemStack item = new ItemStack(material == null ? Material.PAPER : material);
        ItemMeta meta = item.getItemMeta();
        if (meta != null) {
            meta.displayName(legacy(title));
            meta.lore(lore.stream().map(this::legacy).toList());
            meta.addItemFlags(ItemFlag.HIDE_ATTRIBUTES, ItemFlag.HIDE_ENCHANTS);
            item.setItemMeta(meta);
        }
        inventory.setItem(slot, item);
    }

    private boolean registrationOpen(JdbcStorage.Raffle raffle) {
        long now = System.currentTimeMillis();
        return raffle != null && raffle.status().equals("OPEN") && now >= raffle.startsAt() && now < raffle.endsAt();
    }

    private String statusLabel(JdbcStorage.Raffle raffle) {
        if (raffle.status().equals("OPEN") && !registrationOpen(raffle)) {
            return System.currentTimeMillis() < raffle.startsAt() ? "ещё не начался" : "приём завершён, ожидание розыгрыша";
        }
        return switch (raffle.status()) { case "OPEN" -> "приём участников"; case "DRAWING" -> "идёт розыгрыш"; case "COMPLETED" -> "завершён"; case "ARCHIVED" -> "архивирован"; default -> raffle.status(); };
    }

    private String deliveryLabel(String state) {
        return switch (state) {
            case "NOT_READY" -> "ожидает объявления";
            case "MANUAL_PENDING" -> "ожидает ручной выдачи";
            case "DELIVERED" -> "выдано";
            case "NEEDS_REVIEW" -> "нужна проверка администратора";
            case "CLAIMED" -> "статус выдачи не подтверждён";
            case "PENDING" -> "ожидает выдачи";
            case "DISPATCHED" -> "команда передана серверу / проверена";
            case "NO_COMMAND" -> "команды не настроены";
            case "NO_WINNER" -> "победителя нет";
            default -> state;
        };
    }

    private String formatDate(long epochMillis) {
        return Instant.ofEpochMilli(epochMillis).atZone(ZoneId.of("Europe/Moscow")).format(DATE_FORMAT);
    }

    private String duration(long millis) {
        long seconds = Math.max(0, millis / 1000);
        long hours = seconds / 3600;
        long minutes = (seconds % 3600) / 60;
        long remaining = seconds % 60;
        return hours > 0 ? hours + " ч " + minutes + " мин" : minutes + " мин " + remaining + " сек";
    }

    private final class RaffleAnimator {
        private BossBar bar;
        private boolean active;
        private boolean resuming;
        private String raffleId;
        private List<String> entrantNames = List.of();
        private Map<Integer, List<String>> candidatesByPrize = Map.of();
        private List<JdbcStorage.Prize> pending = List.of();
        private int prizeIndex;
        private BukkitTask currentTask;

        void start(JdbcStorage.DrawState state) {
            if (state == null || state.raffle() == null || !state.raffle().status().equals("DRAWING")) return;
            raffleId = state.raffle().id();
            currentRaffle = state.raffle();
            entrantNames = state.entrantNames();
            Map<Integer, List<String>> candidates = new HashMap<>();
            Set<String> remaining = new java.util.LinkedHashSet<>(entrantNames);
            for (JdbcStorage.Prize prize : state.prizes()) {
                candidates.put(prize.place(), List.copyOf(remaining));
                if (prize.winnerName() != null) remaining.remove(prize.winnerName());
            }
            candidatesByPrize = Map.copyOf(candidates);
            pending = state.prizes().stream().filter(prize -> prize.revealState().equals("PENDING"))
                    .toList();
            prizeIndex = 0;
            active = true;
            if (pending.isEmpty()) { stop(); return; }
            broadcast(PREFIX + "&dНачинается новогодняя рулетка MagicMC!");
            animateNext();
        }

        void resume(String id) {
            if (active || resuming) return;
            resuming = true;
            db(() -> storage.startDraw(id), (state, error) -> {
                resuming = false;
                if (error != null || state == null) { send(Bukkit.getConsoleSender(), "&cНе удалось восстановить рулетку."); return; }
                if (currentRaffle != null && id.equals(currentRaffle.id())) start(state);
            });
        }

        void addAudience(Player player) { if (bar != null && active) bar.addPlayer(player); }

        private void animateNext() {
            if (!active || prizeIndex >= pending.size()) { stop(); return; }
            JdbcStorage.Prize prize = pending.get(prizeIndex);
            if (bar != null) bar.removeAll();
            bar = Bukkit.createBossBar("", giftConfig.barColor(), giftConfig.barStyle());
            for (Player player : Bukkit.getOnlinePlayers()) bar.addPlayer(player);
            int frames = 28;
            int durationTicks = Math.max(20, giftConfig.rouletteDurationSeconds() * 20);
            double totalWeight = 0;
            for (int i = 0; i < frames; i++) totalWeight += 1 + 8 * Math.pow((double) i / (frames - 1), 3);
            int frame = 0;
            animateFrame(prize, frame, frames, durationTicks, totalWeight);
        }

        private void animateFrame(JdbcStorage.Prize prize, int frame, int frames, int durationTicks, double totalWeight) {
            if (!active) return;
            if (frame >= frames) { reveal(prize); return; }
            List<String> candidates = candidatesByPrize.getOrDefault(prize.place(), List.of());
            String shown = frame == frames - 1
                    ? (prize.winnerName() == null ? "победителя нет" : prize.winnerName())
                    : candidates.isEmpty() ? "нет участников с билетами" : candidates.get(animationRandom.nextInt(candidates.size()));
            bar.setTitle(ChatColor.translateAlternateColorCodes('&', "&d" + prize.place() + " место: &f" + prize.title() + " &8| &b" + shown));
            bar.setProgress(Math.max(0.0, 1.0 - (double) frame / frames));
            String sound = frame % 2 == 0 ? giftConfig.rouletteSound() : "minecraft:block.note_block.pling";
            for (Player player : Bukkit.getOnlinePlayers()) {
                try { player.playSound(player.getLocation(), sound, SoundCategory.MASTER, 0.45f, 0.75f + frame * 0.018f, animationRandom.nextLong()); }
                catch (IllegalArgumentException ignored) { /* Audio is cosmetic; the draw must continue. */ }
            }
            double weight = 1 + 8 * Math.pow((double) frame / (frames - 1), 3);
            long delay = Math.max(1, Math.round(durationTicks * weight / totalWeight));
            currentTask = Bukkit.getScheduler().runTaskLater(Main.this,
                    () -> animateFrame(prize, frame + 1, frames, durationTicks, totalWeight), delay);
        }

        private void reveal(JdbcStorage.Prize prize) {
            db(() -> storage.revealPrize(raffleId, prize.place()) ? storage.getRaffle(raffleId) : null, (raffle, error) -> {
                if (error != null || raffle == null) { stop(); notifyAdmins("&cMagicGift: сохранение результата приза не удалось, проверьте БД."); return; }
                currentRaffle = raffle;
                JdbcStorage.Prize decided = pending.get(prizeIndex);
                if (decided.winnerName() == null) {
                    bar.setTitle(ChatColor.translateAlternateColorCodes('&', "&d" + prize.place() + " место: &f" + prize.title() + " &8| &7победителя нет"));
                    bar.setProgress(1.0);
                    broadcast(PREFIX + "&eДля " + prize.place() + " места не хватило участников с билетами.");
                } else {
                    bar.setTitle(ChatColor.translateAlternateColorCodes('&', "&d" + prize.place() + " место: &f" + prize.title() + " &8| &6" + decided.winnerName()));
                    bar.setProgress(1.0);
                    broadcast(PREFIX + "&6" + prize.place() + " место: &f" + decided.winnerName() + " &7получает &e" + prize.title() + "&7!");
                    Player winner = Bukkit.getPlayer(UUID.fromString(decided.winnerUuid()));
                    if (winner != null) {
                        try {
                            winner.playSound(winner.getLocation(), giftConfig.winSound(), SoundCategory.MASTER, 1.0f, 1.0f, animationRandom.nextLong());
                            Particle particle = giftConfig.particle();
                            if (particle != null) winner.spawnParticle(particle, winner.getLocation().add(0, 1.2, 0), giftConfig.particleCount(), 0.8, 1.0, 0.8);
                        } catch (RuntimeException ex) { getLogger().warning("Не удалось показать визуальный эффект MagicGift"); }
                    }
                    if (!prize.manual()) dispatchPrize(raffleId, prize.place());
                }
                prizeIndex++;
                currentTask = Bukkit.getScheduler().runTaskLater(Main.this, this::animateNext, giftConfig.roulettePauseSeconds() * 20L);
            });
        }

        void stop() {
            active = false;
            if (currentTask != null) currentTask.cancel();
            if (bar != null) { bar.removeAll(); bar = null; }
        }
    }

    private enum HolderKind { MAIN, CONTACT_CONFIRM }
    private enum Signal { MOVE, BLOCK, INTERACT, COMBAT }
    private record ProgressWrite(String raffleId, UUID uuid, String playerName, long activeMillis) {}
    private record AdminConfirmation(String action, String raffleId, long expiresAtNanos) {}

    private static final class ActivitySession {
        private final String raffleId;
        private final UUID uuid;
        private final String playerName;
        private final ActivityTracker tracker;
        private final ActivitySignalGate signalGate;
        private long lastScheduledMillis;
        private long lastScheduledTickets;
        private long lastPersistedMillis;
        private long lastPersistedTickets;
        private long lastNotifiedTickets;
        private boolean paused;
        private boolean finalizing;
        private boolean dirty;
        private int pendingWrites;
        private long writeSequence;
        private long finalizingWriteId;
        private boolean finalizingWriteSucceeded;

        private ActivitySession(String raffleId, UUID uuid, String playerName, ActivityTracker tracker,
                                ActivitySignalGate signalGate, long activeMillis, long tickets) {
            this.raffleId = raffleId;
            this.uuid = uuid;
            this.playerName = playerName;
            this.tracker = tracker;
            this.signalGate = signalGate;
            lastScheduledMillis = activeMillis;
            lastPersistedMillis = activeMillis;
            lastScheduledTickets = tickets;
            lastPersistedTickets = tickets;
            lastNotifiedTickets = tickets;
        }
    }

    private static final class GiftHolder implements InventoryHolder {
        private final HolderKind kind;
        private final UUID owner;
        private final String raffleId;
        private Inventory inventory;
        private ParticipationSlot participationSlot = ParticipationSlot.REGISTRATION_CLOSED;
        private GiftHolder(HolderKind kind, UUID owner, String raffleId) { this.kind = kind; this.owner = owner; this.raffleId = raffleId; }
        @Override public Inventory getInventory() { return inventory; }
    }

    private record GiftConfig(String raffleName, long startsAt, long endsAt, long ticketIntervalMillis, long ticketsPerInterval,
                              long afkTimeoutMillis, int checkpointSeconds, double movementMinDistance, int movementCooldownSeconds,
                              int actionCooldownSeconds, int stationaryCombatLimitSeconds, double stationaryCombatResetDistance,
                              Set<String> allowedWorlds, long contactRetentionDays,
                              String menuTitle, String backgroundMaterial, Map<String, String> menuIcons,
                              int rouletteDurationSeconds, int roulettePauseSeconds, BarColor barColor, BarStyle barStyle,
                              boolean reverseRevealOrder,
                              String rouletteSound, String winSound, Particle particle, int particleCount,
                              JdbcStorage.DatabaseSettings databaseSettings, List<JdbcStorage.PrizeConfig> prizes) {
        static GiftConfig read(Main plugin) {
            var config = plugin.getConfig();
            String type = config.getString("storage.type", "sqlite");
            int timeout = config.getInt("storage.mysql.connection-timeout-seconds", 5);
            JdbcStorage.DatabaseSettings database = new JdbcStorage.DatabaseSettings(type,
                    config.getString("storage.sqlite-file", "magicgift.db"), config.getString("storage.mysql.host", "127.0.0.1"),
                    config.getInt("storage.mysql.port", 3306), config.getString("storage.mysql.database", "magicgift"),
                    config.getString("storage.mysql.username", "magicgift"), config.getString("storage.mysql.password", ""),
                    config.getBoolean("storage.mysql.use-ssl", true), Math.max(1000, timeout * 1000));
            String starts = config.getString("raffle.starts-at", "2026-12-23T00:00:00+03:00");
            String ends = config.getString("raffle.ends-at", "2027-01-01T00:00:00+03:00");
            long interval = Math.multiplyExact(config.getLong("raffle.ticket-interval-seconds", 3600), 1000);
            long ticketCount = config.getLong("raffle.tickets-per-interval", 1);
            if (interval <= 0 || ticketCount <= 0) throw new IllegalArgumentException("Интервал и число билетов должны быть больше нуля");
            List<JdbcStorage.PrizeConfig> prizes = new ArrayList<>();
            for (Map<?, ?> map : config.getMapList("prizes")) {
                int place = number(map.get("place"), prizes.size() + 1);
                String title = string(map.get("title"), "Приз " + place);
                String icon = string(map.get("icon"), "PAPER");
                validateIcon(icon, "иконка приза");
                String description = string(map.get("description"), "Новогодний приз MagicMC");
                boolean manual = Boolean.parseBoolean(string(map.get("manual"), "false"));
                List<String> commands = new ArrayList<>();
                Object raw = map.get("commands");
                if (raw instanceof List<?> list) for (Object entry : list) if (entry != null && !entry.toString().isBlank()) commands.add(entry.toString());
                if (!manual && commands.isEmpty()) throw new IllegalArgumentException("Для автоматического приза " + place + " нужна команда");
                if (commands.stream().anyMatch(command -> command.contains("\n") || command.contains("\r"))) {
                    throw new IllegalArgumentException("Многострочная команда приза " + place);
                }
                prizes.add(new JdbcStorage.PrizeConfig(place, title, icon, description, manual, List.copyOf(commands)));
            }
            prizes.sort(Comparator.comparingInt(JdbcStorage.PrizeConfig::place));
            if (prizes.isEmpty()) throw new IllegalArgumentException("В config.yml нужен хотя бы один приз");
            for (int i = 0; i < prizes.size(); i++) if (prizes.get(i).place() != i + 1) throw new IllegalArgumentException("Номера призов должны идти подряд с 1");
            Set<String> worlds = new HashSet<>();
            for (String world : config.getStringList("activity.allowed-worlds")) worlds.add(world.toLowerCase(Locale.ROOT));
            int combatLimit = config.getInt("activity.stationary-combat-limit-seconds", 600);
            double combatResetDistance = config.getDouble("activity.stationary-combat-reset-distance", 8.0);
            if (combatLimit < 0 || !Double.isFinite(combatResetDistance) || combatResetDistance < 1
                    || combatResetDistance > 128) {
                throw new IllegalArgumentException("Лимит боя должен быть >= 0, дистанция восстановления 1–128 блоков");
            }
            Map<String, String> menuIcons = new HashMap<>();
            Map<String, String> defaultIcons = Map.ofEntries(
                    Map.entry("raffle", "NETHER_STAR"), Map.entry("tickets", "SNOWBALL"),
                    Map.entry("participants", "PLAYER_HEAD"), Map.entry("chance", "FIREWORK_ROCKET"),
                    Map.entry("progress", "CLOCK"), Map.entry("end-date", "CLOCK"),
                    Map.entry("contact", "WRITABLE_BOOK"), Map.entry("consent-yes", "LIME_DYE"),
                    Map.entry("consent-no", "GRAY_DYE"), Map.entry("join", "EMERALD"),
                    Map.entry("closed", "BARRIER"), Map.entry("participating", "EMERALD"),
                    Map.entry("refresh", "SUNFLOWER"));
            for (Map.Entry<String, String> entry : defaultIcons.entrySet()) {
                String icon = config.getString("menu.icons." + entry.getKey(), entry.getValue());
                validateIcon(icon, "иконка меню " + entry.getKey());
                menuIcons.put(entry.getKey(), icon);
            }
            validateIcon(config.getString("menu.background", "BLACK_STAINED_GLASS_PANE"), "фон меню");
            Particle particle;
            try { particle = Particle.valueOf(config.getString("roulette.particle", "FIREWORK").toUpperCase(Locale.ROOT)); }
            catch (IllegalArgumentException e) { particle = null; }
            if (particle != null && particle.getDataType() != Void.class) throw new IllegalArgumentException("roulette.particle требует дополнительных данных");
            BarColor barColor;
            BarStyle barStyle;
            try {
                barColor = BarColor.valueOf(config.getString("roulette.bar-color", "PURPLE").toUpperCase(Locale.ROOT));
                barStyle = BarStyle.valueOf(config.getString("roulette.bar-style", "SOLID").toUpperCase(Locale.ROOT));
                long startAt = OffsetDateTime.parse(starts).toInstant().toEpochMilli();
                long endAt = OffsetDateTime.parse(ends).toInstant().toEpochMilli();
                if (endAt <= startAt) throw new IllegalArgumentException("raffle.ends-at должен быть позже starts-at");
                String revealOrder = config.getString("roulette.reveal-order", "reverse").toLowerCase(Locale.ROOT);
                if (!revealOrder.equals("reverse") && !revealOrder.equals("forward")) {
                    throw new IllegalArgumentException("roulette.reveal-order должен быть reverse или forward");
                }
                return new GiftConfig(config.getString("raffle.name", "Новогодний розыгрыш MagicMC"), startAt, endAt,
                        interval, ticketCount, TimeUnit.SECONDS.toMillis(Math.max(30, config.getLong("activity.afk-timeout-seconds", 300))),
                        Math.max(5, config.getInt("activity.checkpoint-seconds", 20)),
                        Math.max(0.25, config.getDouble("activity.movement-min-distance", 1.25)),
                        Math.max(1, config.getInt("activity.movement-cooldown-seconds", 3)),
                        Math.max(1, config.getInt("activity.action-cooldown-seconds", 2)),
                        combatLimit, combatResetDistance, Set.copyOf(worlds),
                        Math.max(1, config.getLong("privacy.contact-retention-days", 90)),
                        config.getString("menu.title", "&5✦ &bНовогодний розыгрыш &5✦"),
                        config.getString("menu.background", "BLACK_STAINED_GLASS_PANE"),
                        Map.copyOf(menuIcons),
                        Math.clamp(config.getInt("roulette.duration-seconds", 8), 2, 120),
                        Math.clamp(config.getInt("roulette.pause-seconds", 3), 1, 60),
                        barColor, barStyle,
                        revealOrder.equals("reverse"),
                        config.getString("roulette.sound", "minecraft:ui.button.click"),
                        config.getString("roulette.win-sound", "minecraft:entity.player.levelup"), particle,
                        Math.clamp(config.getInt("roulette.particle-count", 60), 1, 500), database, List.copyOf(prizes));
            } catch (java.time.format.DateTimeParseException e) {
                throw new IllegalArgumentException("Даты starts-at и ends-at должны быть ISO-8601 с часовым поясом");
            }
        }

        private static void validateIcon(String icon, String field) {
            Material value = Material.matchMaterial(icon);
            if (value == null || value.isAir() || !value.isItem()) {
                throw new IllegalArgumentException("Некорректный материал: " + field + "=" + icon);
            }
        }

        private static int number(Object value, int fallback) {
            if (value instanceof Number number) return number.intValue();
            try { return value == null ? fallback : Integer.parseInt(value.toString()); }
            catch (NumberFormatException ignored) { return fallback; }
        }
        private static String string(Object value, String fallback) { return value == null ? fallback : value.toString(); }

    }
}
