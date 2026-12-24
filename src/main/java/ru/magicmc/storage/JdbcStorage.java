package ru.magicmc.storage;

import ru.magicmc.core.TicketProgress;
import ru.magicmc.core.WeightedDraw;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.UUID;
import java.security.SecureRandom;
import java.time.Clock;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** JDBC store. The plugin calls every method on one serial background executor. */
public final class JdbcStorage implements AutoCloseable {
    private final String jdbcUrl;
    private final Properties properties;
    private final boolean sqlite;
    private final SecureRandom secureRandom = new SecureRandom();
    private Connection connection;
    private final Clock clock;
    private long lastValidationNanos;

    public JdbcStorage(Path dataFolder, DatabaseSettings settings) throws Exception {
        this(dataFolder, settings, Clock.systemUTC());
    }

    JdbcStorage(Path dataFolder, DatabaseSettings settings, Clock clock) throws Exception {
        this.clock = Objects.requireNonNull(clock);
        Path folder = dataFolder.toAbsolutePath().normalize();
        Files.createDirectories(folder);
        properties = new Properties();
        if (settings.type().equalsIgnoreCase("sqlite")) {
            sqlite = true;
            Path file = folder.resolve(settings.sqliteFile()).normalize();
            if (!file.startsWith(folder)) throw new IllegalArgumentException("Файл SQLite должен быть внутри папки MagicGift");
            Files.createDirectories(file.getParent());
            jdbcUrl = "jdbc:sqlite:" + file;
        } else if (settings.type().equalsIgnoreCase("mysql") || settings.type().equalsIgnoreCase("mariadb")) {
            sqlite = false;
            String host = settings.host();
            if (host.isBlank() || host.contains("/") || host.contains("?")) throw new IllegalArgumentException("Некорректный адрес базы данных");
            jdbcUrl = "jdbc:mariadb://" + host + ":" + settings.port() + "/" + settings.database()
                    + "?connectTimeout=" + settings.connectionTimeoutMillis() + "&socketTimeout=" + settings.connectionTimeoutMillis()
                    + "&sslMode=" + (settings.useSsl() ? "verify-full" : "disable");
            properties.setProperty("user", settings.username());
            properties.setProperty("password", settings.password());
        } else {
            throw new IllegalArgumentException("storage.type должен быть sqlite, mysql или mariadb");
        }
        openConnection();
    }

    private void openConnection() throws SQLException {
        connection = DriverManager.getConnection(jdbcUrl, properties);
        lastValidationNanos = System.nanoTime();
        if (sqlite) {
            try (Statement statement = connection.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute("PRAGMA foreign_keys=ON");
            }
        }
    }

    /** Called by the serial worker before a new operation. Never replay a failed write. */
    public void ensureConnected() throws SQLException {
        boolean validate = !sqlite && System.nanoTime() - lastValidationNanos >= TimeUnit.SECONDS.toNanos(15);
        if (connection == null || connection.isClosed() || (validate && !connection.isValid(2))) {
            if (connection != null) connection.close();
            openConnection();
        } else if (validate) {
            lastValidationNanos = System.nanoTime();
        }
    }

    /** A transport failure is ambiguous; validate the connection before the next operation, never replay this one. */
    public void noteFailure(Exception exception) {
        if (exception instanceof SQLException sql && sql.getSQLState() != null && sql.getSQLState().startsWith("08")) {
            lastValidationNanos = System.nanoTime() - TimeUnit.SECONDS.toNanos(15);
        }
    }

    public void initialize() throws SQLException {
        String[] ddl = {
                "CREATE TABLE IF NOT EXISTS mg_raffles (id VARCHAR(36) PRIMARY KEY, name VARCHAR(160) NOT NULL, status VARCHAR(24) NOT NULL, starts_at BIGINT NOT NULL, ends_at BIGINT NOT NULL, interval_ms BIGINT NOT NULL, tickets_per_interval BIGINT NOT NULL, created_at BIGINT NOT NULL, drawn_at BIGINT NOT NULL DEFAULT 0)",
                "CREATE TABLE IF NOT EXISTS mg_players (raffle_id VARCHAR(36) NOT NULL, player_uuid VARCHAR(36) NOT NULL, player_name VARCHAR(32) NOT NULL, registered INTEGER NOT NULL, active_ms BIGINT NOT NULL DEFAULT 0, tickets BIGINT NOT NULL DEFAULT 0, PRIMARY KEY (raffle_id, player_uuid))",
                "CREATE TABLE IF NOT EXISTS mg_contacts (raffle_id VARCHAR(36) NOT NULL, player_uuid VARCHAR(36) NOT NULL, contact_value VARCHAR(128) NOT NULL, consent_at BIGINT NOT NULL, updated_at BIGINT NOT NULL, PRIMARY KEY (raffle_id, player_uuid))",
                "CREATE TABLE IF NOT EXISTS mg_prizes (raffle_id VARCHAR(36) NOT NULL, prize_no INTEGER NOT NULL, title VARCHAR(160) NOT NULL, icon VARCHAR(64) NOT NULL, description VARCHAR(512) NOT NULL, manual INTEGER NOT NULL, draw_order INTEGER NOT NULL DEFAULT 0, winner_uuid VARCHAR(36), winner_name VARCHAR(32), reveal_state VARCHAR(24) NOT NULL, delivery_state VARCHAR(24) NOT NULL, PRIMARY KEY (raffle_id, prize_no), UNIQUE (raffle_id,winner_uuid))",
                "CREATE TABLE IF NOT EXISTS mg_prize_commands (raffle_id VARCHAR(36) NOT NULL, prize_no INTEGER NOT NULL, command_index INTEGER NOT NULL, command_text TEXT NOT NULL, status VARCHAR(24) NOT NULL, PRIMARY KEY (raffle_id, prize_no, command_index))",
                "CREATE TABLE IF NOT EXISTS mg_draw_entries (raffle_id VARCHAR(36) NOT NULL, player_uuid VARCHAR(36) NOT NULL, player_name VARCHAR(32) NOT NULL, tickets BIGINT NOT NULL, PRIMARY KEY (raffle_id, player_uuid))"
        };
        try (Statement statement = connection.createStatement()) {
            for (String sql : ddl) statement.execute(sql);
        }
    }

    public Raffle getOrCreateCurrent(String name, long startsAt, long endsAt, long intervalMs,
                                     long ticketsPerInterval, List<PrizeConfig> prizes) throws SQLException {
        Raffle current = findCurrent();
        if (current != null) return current;
        return createRaffle(name, startsAt, endsAt, intervalMs, ticketsPerInterval, prizes);
    }

    public Raffle resetRaffle(String oldId, String name, long startsAt, long endsAt, long intervalMs,
                              long ticketsPerInterval, List<PrizeConfig> prizes) throws SQLException {
        return transaction(() -> {
            Raffle old = getRaffle(oldId);
            if (old == null) throw new IllegalStateException("Раунд не найден");
            if (old.status().equals("OPEN")) {
                try (PreparedStatement query = connection.prepareStatement(
                        "SELECT 1 FROM mg_players WHERE raffle_id=? AND registered=1 LIMIT 1")) {
                    query.setString(1, oldId);
                    try (ResultSet rows = query.executeQuery()) {
                        if (rows.next()) throw new IllegalStateException("Нельзя архивировать открытый раунд с зарегистрированными участниками");
                    }
                }
            }
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE mg_raffles SET status='ARCHIVED' WHERE id=? AND status NOT IN ('ARCHIVED','DRAWING')")) {
                update.setString(1, oldId);
                if (update.executeUpdate() != 1) throw new IllegalStateException("Активную рулетку нельзя сбросить; раунд не изменён");
            }
            return insertRaffle(name, startsAt, endsAt, intervalMs, ticketsPerInterval, prizes);
        });
    }

    private Raffle createRaffle(String name, long startsAt, long endsAt, long intervalMs,
                                long ticketsPerInterval, List<PrizeConfig> prizes) throws SQLException {
        return transaction(() -> insertRaffle(name, startsAt, endsAt, intervalMs, ticketsPerInterval, prizes));
    }

    private Raffle insertRaffle(String name, long startsAt, long endsAt, long intervalMs,
                                long ticketsPerInterval, List<PrizeConfig> prizes) throws SQLException {
        if (endsAt <= startsAt || intervalMs <= 0 || ticketsPerInterval <= 0) {
            throw new IllegalArgumentException("Проверьте даты розыгрыша и период начисления билетов");
        }
        String id = UUID.randomUUID().toString();
        long now = clock.millis();
        try (PreparedStatement insert = connection.prepareStatement(
                "INSERT INTO mg_raffles (id,name,status,starts_at,ends_at,interval_ms,tickets_per_interval,created_at,drawn_at) VALUES (?,?,?,?,?,?,?,?,0)")) {
            insert.setString(1, id);
            insert.setString(2, name);
            insert.setString(3, "OPEN");
            insert.setLong(4, startsAt);
            insert.setLong(5, endsAt);
            insert.setLong(6, intervalMs);
            insert.setLong(7, ticketsPerInterval);
            insert.setLong(8, now);
            insert.executeUpdate();
        }
        for (PrizeConfig prize : prizes) {
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO mg_prizes (raffle_id,prize_no,title,icon,description,manual,winner_uuid,winner_name,reveal_state,delivery_state) VALUES (?,?,?,?,?,?,NULL,NULL,'PENDING','NOT_READY')")) {
                insert.setString(1, id);
                insert.setInt(2, prize.place());
                insert.setString(3, prize.title());
                insert.setString(4, prize.icon());
                insert.setString(5, prize.description());
                insert.setInt(6, prize.manual() ? 1 : 0);
                insert.executeUpdate();
            }
            for (int i = 0; i < prize.commands().size(); i++) {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO mg_prize_commands (raffle_id,prize_no,command_index,command_text,status) VALUES (?,?,?,?, 'PENDING')")) {
                    insert.setString(1, id);
                    insert.setInt(2, prize.place());
                    insert.setInt(3, i);
                    insert.setString(4, prize.commands().get(i));
                    insert.executeUpdate();
                }
            }
        }
        return new Raffle(id, name, "OPEN", startsAt, endsAt, intervalMs, ticketsPerInterval);
    }

    public Raffle findCurrent() throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id,name,status,starts_at,ends_at,interval_ms,tickets_per_interval FROM mg_raffles WHERE status<>'ARCHIVED' ORDER BY created_at DESC LIMIT 1");
             ResultSet rows = query.executeQuery()) {
            return rows.next() ? readRaffle(rows) : null;
        }
    }

    public Raffle getRaffle(String id) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT id,name,status,starts_at,ends_at,interval_ms,tickets_per_interval FROM mg_raffles WHERE id=?")) {
            query.setString(1, id);
            try (ResultSet rows = query.executeQuery()) { return rows.next() ? readRaffle(rows) : null; }
        }
    }

    public Overview getOverview(String raffleId, UUID playerId) throws SQLException {
        Raffle raffle = getRaffle(raffleId);
        if (raffle == null) return null;
        long participants = 0;
        long tickets = 0;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT COUNT(*),COALESCE(SUM(tickets),0) FROM mg_players WHERE raffle_id=? AND registered=1")) {
            query.setString(1, raffleId);
            try (ResultSet rows = query.executeQuery()) { if (rows.next()) { participants = rows.getLong(1); tickets = rows.getLong(2); } }
        }
        Participant self = null;
        boolean hasContact = false;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT player_name,active_ms,tickets,registered FROM mg_players WHERE raffle_id=? AND player_uuid=?")) {
            query.setString(1, raffleId);
            query.setString(2, playerId.toString());
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next() && rows.getInt("registered") != 0) {
                    self = new Participant(playerId, rows.getString("player_name"), rows.getLong("active_ms"), rows.getLong("tickets"));
                }
            }
        }
        try (PreparedStatement query = connection.prepareStatement("SELECT 1 FROM mg_contacts WHERE raffle_id=? AND player_uuid=?")) {
            query.setString(1, raffleId);
            query.setString(2, playerId.toString());
            try (ResultSet rows = query.executeQuery()) { hasContact = rows.next(); }
        }
        return new Overview(raffle, participants, tickets, self, hasContact, listPrizes(raffleId, false));
    }

    public String getPlayerName(String raffleId, UUID playerId) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement("SELECT player_name FROM mg_players WHERE raffle_id=? AND player_uuid=?")) {
            query.setString(1, raffleId);
            query.setString(2, playerId.toString());
            try (ResultSet rows = query.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
        }
    }

    public void saveContact(String raffleId, UUID playerId, String playerName, String contact) throws SQLException {
        transaction(() -> {
            requireContactEditable(raffleId, playerId);
            long now = clock.millis();
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE mg_contacts SET contact_value=?,consent_at=?,updated_at=? WHERE raffle_id=? AND player_uuid=?")) {
                update.setString(1, contact);
                update.setLong(2, now);
                update.setLong(3, now);
                update.setString(4, raffleId);
                update.setString(5, playerId.toString());
                if (update.executeUpdate() == 0) {
                    try (PreparedStatement insert = connection.prepareStatement(
                            "INSERT INTO mg_contacts (raffle_id,player_uuid,contact_value,consent_at,updated_at) VALUES (?,?,?,?,?)")) {
                        insert.setString(1, raffleId);
                        insert.setString(2, playerId.toString());
                        insert.setString(3, contact);
                        insert.setLong(4, now);
                        insert.setLong(5, now);
                        insert.executeUpdate();
                    }
                }
            }
            ensurePlayerRow(raffleId, playerId, playerName);
            return null;
        });
    }

    public boolean register(String raffleId, UUID playerId, String playerName) throws SQLException {
        return transaction(() -> {
            Raffle raffle = getRaffle(raffleId);
            long now = clock.millis();
            if (raffle == null || !raffle.status().equals("OPEN") || now < raffle.startsAt() || now >= raffle.endsAt()) return false;
            try (PreparedStatement contact = connection.prepareStatement("SELECT 1 FROM mg_contacts WHERE raffle_id=? AND player_uuid=? AND consent_at>0")) {
                contact.setString(1, raffleId);
                contact.setString(2, playerId.toString());
                try (ResultSet rows = contact.executeQuery()) { if (!rows.next()) return false; }
            }
            ensurePlayerRow(raffleId, playerId, playerName);
            try (PreparedStatement update = connection.prepareStatement("UPDATE mg_players SET registered=1,player_name=? WHERE raffle_id=? AND player_uuid=?")) {
                update.setString(1, playerName);
                update.setString(2, raffleId);
                update.setString(3, playerId.toString());
                return update.executeUpdate() == 1;
            }
        });
    }

    public WithdrawResult withdraw(String raffleId, UUID playerId) throws SQLException {
        return transaction(() -> {
            Raffle raffle = getRaffle(raffleId);
            if (raffle == null) return WithdrawResult.NOT_FOUND;
            try (PreparedStatement deleteContact = connection.prepareStatement("DELETE FROM mg_contacts WHERE raffle_id=? AND player_uuid=?")) {
                deleteContact.setString(1, raffleId);
                deleteContact.setString(2, playerId.toString());
                deleteContact.executeUpdate();
            }
            if (raffle.status().equals("OPEN")) {
                try (PreparedStatement deletePlayer = connection.prepareStatement("DELETE FROM mg_players WHERE raffle_id=? AND player_uuid=?")) {
                    deletePlayer.setString(1, raffleId);
                    deletePlayer.setString(2, playerId.toString());
                    deletePlayer.executeUpdate();
                }
                return WithdrawResult.REMOVED;
            }
            return WithdrawResult.CONTACT_REMOVED;
        });
    }

    private void ensurePlayerRow(String raffleId, UUID playerId, String playerName) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("UPDATE mg_players SET player_name=? WHERE raffle_id=? AND player_uuid=?")) {
            update.setString(1, playerName);
            update.setString(2, raffleId);
            update.setString(3, playerId.toString());
            if (update.executeUpdate() == 0) {
                try (PreparedStatement insert = connection.prepareStatement(
                        "INSERT INTO mg_players (raffle_id,player_uuid,player_name,registered,active_ms,tickets) VALUES (?,?,?,0,0,0)")) {
                    insert.setString(1, raffleId);
                    insert.setString(2, playerId.toString());
                    insert.setString(3, playerName);
                    insert.executeUpdate();
                }
            }
        }
    }

    public boolean saveProgress(String raffleId, UUID playerId, String playerName, long activeMillis) throws SQLException {
        Raffle raffle = getRaffle(raffleId);
        if (raffle == null || !raffle.status().equals("OPEN")) return false;
        long tickets = TicketProgress.calculate(activeMillis, raffle.intervalMillis(), raffle.ticketsPerInterval()).tickets();
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE mg_players SET player_name=?,tickets=CASE WHEN active_ms<? THEN ? ELSE tickets END,active_ms=CASE WHEN active_ms<? THEN ? ELSE active_ms END WHERE raffle_id=? AND player_uuid=? AND registered=1")) {
            update.setString(1, playerName);
            update.setLong(2, activeMillis);
            update.setLong(3, tickets);
            update.setLong(4, activeMillis);
            update.setLong(5, activeMillis);
            update.setString(6, raffleId);
            update.setString(7, playerId.toString());
            if (update.executeUpdate() == 1) return true;
        }
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM mg_players WHERE raffle_id=? AND player_uuid=? AND registered=1")) {
            query.setString(1, raffleId);
            query.setString(2, playerId.toString());
            try (ResultSet rows = query.executeQuery()) { return rows.next(); }
        }
    }

    public List<Participant> participants(String raffleId, int page, int pageSize) throws SQLException {
        long offset = Math.max(0L, (long) page - 1) * pageSize;
        List<Participant> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT player_uuid,player_name,active_ms,tickets FROM mg_players WHERE raffle_id=? AND registered=1 ORDER BY tickets DESC,player_name LIMIT ? OFFSET ?")) {
            query.setString(1, raffleId);
            query.setInt(2, pageSize);
            query.setLong(3, offset);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) result.add(new Participant(UUID.fromString(rows.getString(1)), rows.getString(2), rows.getLong(3), rows.getLong(4)));
            }
        }
        return result;
    }

    public String getContact(String raffleId, String playerName) throws SQLException {
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT c.contact_value FROM mg_contacts c JOIN mg_players p ON p.raffle_id=c.raffle_id AND p.player_uuid=c.player_uuid WHERE c.raffle_id=? AND LOWER(p.player_name)=LOWER(?) LIMIT 1")) {
            query.setString(1, raffleId);
            query.setString(2, playerName);
            try (ResultSet rows = query.executeQuery()) { return rows.next() ? rows.getString(1) : null; }
        }
    }

    public DrawState startDraw(String raffleId) throws SQLException {
        return startDraw(raffleId, false);
    }

    /** Selects winners in prize rank order, then persists an independent announcement order. */
    public DrawState startDraw(String raffleId, boolean reverseRevealOrder) throws SQLException {
        return transaction(() -> {
            Raffle raffle = getRaffle(raffleId);
            if (raffle == null) throw new IllegalStateException("Розыгрыш не найден");
            if (raffle.status().equals("DRAWING") || raffle.status().equals("COMPLETED")) return new DrawState(raffle, listPrizes(raffleId, true), drawNames(raffleId));
            if (!raffle.status().equals("OPEN")) throw new IllegalStateException("Раунд нельзя запустить из состояния " + raffle.status());
            if (clock.millis() < raffle.endsAt()) throw new IllegalStateException("Розыгрыш ещё не завершил приём участников");
            try (PreparedStatement update = connection.prepareStatement("UPDATE mg_raffles SET status='DRAWING',drawn_at=? WHERE id=? AND status='OPEN'")) {
                update.setLong(1, clock.millis());
                update.setString(2, raffleId);
                if (update.executeUpdate() != 1) return new DrawState(getRaffle(raffleId), listPrizes(raffleId, true), drawNames(raffleId));
            }
            List<WeightedDraw.Candidate> candidates = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT p.player_uuid,p.player_name,p.tickets FROM mg_players p INNER JOIN mg_contacts c ON c.raffle_id=p.raffle_id AND c.player_uuid=p.player_uuid WHERE p.raffle_id=? AND p.registered=1 AND c.consent_at>0 ORDER BY p.player_uuid")) {
                query.setString(1, raffleId);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) {
                        candidates.add(new WeightedDraw.Candidate(rows.getString(1), rows.getString(2), rows.getLong(3)));
                    }
                }
            }
            try (PreparedStatement insert = connection.prepareStatement(
                    "INSERT INTO mg_draw_entries (raffle_id,player_uuid,player_name,tickets) VALUES (?,?,?,?)")) {
                for (WeightedDraw.Candidate candidate : candidates) {
                    insert.setString(1, raffleId);
                    insert.setString(2, candidate.uuid());
                    insert.setString(3, candidate.name());
                    insert.setLong(4, candidate.tickets());
                    insert.addBatch();
                }
                insert.executeBatch();
            }
            int prizeCount = 0;
            try (PreparedStatement query = connection.prepareStatement("SELECT COUNT(*) FROM mg_prizes WHERE raffle_id=?")) {
                query.setString(1, raffleId);
                try (ResultSet rows = query.executeQuery()) { if (rows.next()) prizeCount = rows.getInt(1); }
            }
            List<WeightedDraw.Candidate> winners = WeightedDraw.choose(candidates, prizeCount, secureRandom);
            for (int i = 0; i < prizeCount; i++) {
                int place = i + 1;
                int drawOrder = reverseRevealOrder ? prizeCount - 1 - i : i;
                WeightedDraw.Candidate winner = i < winners.size() ? winners.get(i) : null;
                try (PreparedStatement update = connection.prepareStatement(
                        "UPDATE mg_prizes SET draw_order=?,winner_uuid=?,winner_name=? WHERE raffle_id=? AND prize_no=?")) {
                    update.setInt(1, drawOrder);
                    if (winner == null) {
                        update.setNull(2, java.sql.Types.VARCHAR);
                        update.setNull(3, java.sql.Types.VARCHAR);
                    } else {
                        update.setString(2, winner.uuid());
                        update.setString(3, winner.name());
                    }
                    update.setString(4, raffleId);
                    update.setInt(5, place);
                    update.executeUpdate();
                }
            }
            return new DrawState(getRaffle(raffleId), listPrizes(raffleId, true), drawNames(raffleId));
        });
    }

    public List<String> drawNames(String raffleId) throws SQLException {
        List<String> names = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT player_name FROM mg_draw_entries WHERE raffle_id=? AND tickets>0 ORDER BY player_uuid")) {
            query.setString(1, raffleId);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) names.add(rows.getString(1)); }
        }
        return names;
    }

    public List<Prize> listPrizes(String raffleId, boolean revealOrder) throws SQLException {
        List<Prize> result = new ArrayList<>();
        String order = revealOrder ? "draw_order ASC" : "prize_no ASC";
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT prize_no,title,icon,description,manual,winner_uuid,winner_name,reveal_state,delivery_state FROM mg_prizes WHERE raffle_id=? ORDER BY " + order)) {
            query.setString(1, raffleId);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    int place = rows.getInt("prize_no");
                    result.add(new Prize(raffleId, place, rows.getString("title"), rows.getString("icon"), rows.getString("description"),
                            rows.getInt("manual") != 0, rows.getString("winner_uuid"), rows.getString("winner_name"),
                            rows.getString("reveal_state"), rows.getString("delivery_state"), listCommandStatuses(raffleId, place)));
                }
            }
        }
        return result;
    }

    public List<RewardRef> pendingRevealedRewards() throws SQLException {
        List<RewardRef> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT DISTINCT p.raffle_id,p.prize_no FROM mg_prizes p JOIN mg_prize_commands c ON c.raffle_id=p.raffle_id AND c.prize_no=p.prize_no WHERE p.reveal_state='REVEALED' AND p.manual=0 AND p.winner_uuid IS NOT NULL AND c.status='PENDING' AND NOT EXISTS (SELECT 1 FROM mg_prize_commands prev WHERE prev.raffle_id=c.raffle_id AND prev.prize_no=c.prize_no AND prev.command_index<c.command_index AND prev.status<>'DISPATCHED') ORDER BY p.raffle_id,p.prize_no");
             ResultSet rows = query.executeQuery()) {
            while (rows.next()) result.add(new RewardRef(rows.getString(1), rows.getInt(2)));
        }
        return List.copyOf(result);
    }

    private List<String> listCommandStatuses(String raffleId, int place) throws SQLException {
        List<String> statuses = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT status FROM mg_prize_commands WHERE raffle_id=? AND prize_no=? ORDER BY command_index")) {
            query.setString(1, raffleId);
            query.setInt(2, place);
            try (ResultSet rows = query.executeQuery()) { while (rows.next()) statuses.add(rows.getString(1)); }
        }
        return statuses;
    }

    public boolean revealPrize(String raffleId, int place) throws SQLException {
        return transaction(() -> {
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE mg_prizes SET reveal_state='REVEALED',delivery_state=CASE WHEN manual=1 AND winner_uuid IS NOT NULL THEN 'MANUAL_PENDING' ELSE delivery_state END WHERE raffle_id=? AND prize_no=? AND reveal_state='PENDING'")) {
                update.setString(1, raffleId);
                update.setInt(2, place);
                if (update.executeUpdate() != 1) return false;
            }
            try (PreparedStatement query = connection.prepareStatement("SELECT COUNT(*) FROM mg_prizes WHERE raffle_id=? AND reveal_state='PENDING'")) {
                query.setString(1, raffleId);
                try (ResultSet rows = query.executeQuery()) {
                    if (rows.next() && rows.getLong(1) == 0) {
                        try (PreparedStatement update = connection.prepareStatement("UPDATE mg_raffles SET status='COMPLETED' WHERE id=? AND status='DRAWING'")) {
                            update.setString(1, raffleId);
                            update.executeUpdate();
                        }
                    }
                }
            }
            return true;
        });
    }

    public CommandClaim claimNextCommand(String raffleId, int place) throws SQLException {
        return transaction(() -> {
            String winnerUuid;
            String winnerName;
            try (PreparedStatement prize = connection.prepareStatement(
                    "SELECT winner_uuid,winner_name FROM mg_prizes WHERE raffle_id=? AND prize_no=? AND reveal_state='REVEALED' AND manual=0")) {
                prize.setString(1, raffleId);
                prize.setInt(2, place);
                try (ResultSet rows = prize.executeQuery()) { if (!rows.next()) return null; winnerUuid = rows.getString(1); winnerName = rows.getString(2); }
            }
            if (winnerUuid == null) return null;
            int index;
            String command;
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT c.command_index,c.command_text FROM mg_prize_commands c WHERE c.raffle_id=? AND c.prize_no=? AND c.status='PENDING' AND NOT EXISTS (SELECT 1 FROM mg_prize_commands prev WHERE prev.raffle_id=c.raffle_id AND prev.prize_no=c.prize_no AND prev.command_index<c.command_index AND prev.status<>'DISPATCHED') ORDER BY c.command_index LIMIT 1")) {
                query.setString(1, raffleId);
                query.setInt(2, place);
                try (ResultSet rows = query.executeQuery()) { if (!rows.next()) return null; index = rows.getInt(1); command = rows.getString(2); }
            }
            try (PreparedStatement update = connection.prepareStatement(
                    "UPDATE mg_prize_commands SET status='CLAIMED' WHERE raffle_id=? AND prize_no=? AND command_index=? AND status='PENDING'")) {
                update.setString(1, raffleId);
                update.setInt(2, place);
                update.setInt(3, index);
                if (update.executeUpdate() != 1) return null;
            }
            return new CommandClaim(raffleId, place, index, winnerUuid, winnerName, command);
        });
    }

    public void finishCommand(CommandClaim claim, boolean dispatched) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE mg_prize_commands SET status=? WHERE raffle_id=? AND prize_no=? AND command_index=? AND status='CLAIMED'")) {
            update.setString(1, dispatched ? "DISPATCHED" : "NEEDS_REVIEW");
            update.setString(2, claim.raffleId());
            update.setInt(3, claim.place());
            update.setInt(4, claim.commandIndex());
            if (update.executeUpdate() != 1) throw new IllegalStateException("Статус выдачи не удалось подтвердить");
        }
    }

    public int recoverClaimedCommands() throws SQLException {
        try (PreparedStatement update = connection.prepareStatement("UPDATE mg_prize_commands SET status='NEEDS_REVIEW' WHERE status='CLAIMED'")) {
            return update.executeUpdate();
        }
    }

    /** An admin has verified the external effect; this never dispatches the command again. */
    public boolean confirmReviewedCommand(String raffleId, int place, int index) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE mg_prize_commands SET status='DISPATCHED' WHERE raffle_id=? AND prize_no=? AND command_index=? AND status='NEEDS_REVIEW'")) {
            update.setString(1, raffleId);
            update.setInt(2, place);
            update.setInt(3, index);
            return update.executeUpdate() == 1;
        }
    }

    public boolean markManualDelivered(String raffleId, int place) throws SQLException {
        try (PreparedStatement update = connection.prepareStatement(
                "UPDATE mg_prizes SET delivery_state='DELIVERED' WHERE raffle_id=? AND prize_no=? AND manual=1 AND winner_uuid IS NOT NULL AND reveal_state='REVEALED' AND delivery_state='MANUAL_PENDING'")) {
            update.setString(1, raffleId);
            update.setInt(2, place);
            return update.executeUpdate() == 1;
        }
    }

    public List<ResultRow> results(int limit) throws SQLException {
        List<ResultRow> result = new ArrayList<>();
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT r.id,r.name,p.prize_no,p.title,p.winner_name,p.reveal_state,p.manual,p.delivery_state FROM mg_prizes p JOIN mg_raffles r ON r.id=p.raffle_id WHERE p.reveal_state='REVEALED' ORDER BY r.created_at DESC,p.prize_no LIMIT ?")) {
            query.setInt(1, limit);
            try (ResultSet rows = query.executeQuery()) {
                while (rows.next()) {
                    boolean manual = rows.getInt(7) != 0;
                    String winnerName = rows.getString(5);
                    String delivery = winnerName == null ? "NO_WINNER"
                            : manual ? rows.getString(8) : summarizeCommands(listCommandStatuses(rows.getString(1), rows.getInt(3)));
                    result.add(new ResultRow(rows.getString(1), rows.getString(2), rows.getInt(3), rows.getString(4),
                            winnerName, rows.getString(6), manual, delivery));
                }
            }
        }
        return result;
    }

    private String summarizeCommands(List<String> statuses) {
        if (statuses.isEmpty()) return "NO_COMMAND";
        if (statuses.contains("NEEDS_REVIEW")) return "NEEDS_REVIEW";
        if (statuses.contains("CLAIMED")) return "CLAIMED";
        if (statuses.contains("PENDING")) return "PENDING";
        return "DISPATCHED";
    }

    public List<UUID> expireContacts(long cutoffMillis) throws SQLException {
        return transaction(() -> {
            List<UUID> openParticipants = new ArrayList<>();
            try (PreparedStatement query = connection.prepareStatement(
                    "SELECT DISTINCT c.player_uuid FROM mg_contacts c JOIN mg_raffles r ON r.id=c.raffle_id WHERE c.updated_at<? AND r.status='OPEN'")) {
                query.setLong(1, cutoffMillis);
                try (ResultSet rows = query.executeQuery()) {
                    while (rows.next()) openParticipants.add(UUID.fromString(rows.getString(1)));
                }
            }
            try (PreparedStatement removeParticipants = connection.prepareStatement(
                    "DELETE FROM mg_players WHERE registered=1 AND EXISTS (SELECT 1 FROM mg_raffles r WHERE r.id=mg_players.raffle_id AND r.status='OPEN') AND EXISTS (SELECT 1 FROM mg_contacts c WHERE c.raffle_id=mg_players.raffle_id AND c.player_uuid=mg_players.player_uuid AND c.updated_at<?)")) {
                removeParticipants.setLong(1, cutoffMillis);
                removeParticipants.executeUpdate();
            }
            try (PreparedStatement delete = connection.prepareStatement("DELETE FROM mg_contacts WHERE updated_at<?")) {
                delete.setLong(1, cutoffMillis);
                delete.executeUpdate();
            }
            return List.copyOf(openParticipants);
        });
    }

    private void requireContactEditable(String raffleId, UUID playerId) throws SQLException {
        Raffle raffle = getRaffle(raffleId);
        if (raffle == null) throw new IllegalStateException("Раунд не найден");
        if (raffle.status().equals("OPEN") || raffle.status().equals("DRAWING")) return;
        try (PreparedStatement query = connection.prepareStatement(
                "SELECT 1 FROM mg_prizes WHERE raffle_id=? AND winner_uuid=? AND manual=1 AND delivery_state='MANUAL_PENDING'")) {
            query.setString(1, raffleId);
            query.setString(2, playerId.toString());
            try (ResultSet rows = query.executeQuery()) {
                if (rows.next()) return;
            }
        }
        throw new IllegalStateException("Раунд завершён, контакт нельзя изменить");
    }

    private Raffle readRaffle(ResultSet rows) throws SQLException {
        return new Raffle(rows.getString("id"), rows.getString("name"), rows.getString("status"), rows.getLong("starts_at"),
                rows.getLong("ends_at"), rows.getLong("interval_ms"), rows.getLong("tickets_per_interval"));
    }

    private <T> T transaction(SqlWork<T> work) throws SQLException {
        boolean oldAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        try {
            T value = work.run();
            connection.commit();
            return value;
        } catch (SQLException | RuntimeException e) {
            try { connection.rollback(); } catch (SQLException rollback) { e.addSuppressed(rollback); }
            throw e;
        } finally {
            connection.setAutoCommit(oldAutoCommit);
        }
    }

    @Override
    public void close() throws SQLException {
        if (connection != null && !connection.isClosed()) connection.close();
    }

    public record DatabaseSettings(String type, String sqliteFile, String host, int port, String database,
                                   String username, String password, boolean useSsl, int connectionTimeoutMillis) {}
    public record Raffle(String id, String name, String status, long startsAt, long endsAt, long intervalMillis, long ticketsPerInterval) {}
    public record PrizeConfig(int place, String title, String icon, String description, boolean manual, List<String> commands) {}
    public record Prize(String raffleId, int place, String title, String icon, String description, boolean manual,
                        String winnerUuid, String winnerName, String revealState, String deliveryState, List<String> commandStatuses) {}
    public record Participant(UUID uuid, String name, long activeMillis, long tickets) {}
    public record Overview(Raffle raffle, long participantCount, long totalTickets, Participant self,
                           boolean hasContact, List<Prize> prizes) {}
    public record DrawState(Raffle raffle, List<Prize> prizes, List<String> entrantNames) {}
    public record CommandClaim(String raffleId, int place, int commandIndex, String winnerUuid,
                               String winnerName, String command) {}
    public record RewardRef(String raffleId, int place) {}
    public record ResultRow(String raffleId, String raffleName, int place, String title, String winnerName,
                            String revealState, boolean manual, String deliveryState) {}
    public enum WithdrawResult { REMOVED, CONTACT_REMOVED, NOT_FOUND }
    @FunctionalInterface private interface SqlWork<T> { T run() throws SQLException; }
}
