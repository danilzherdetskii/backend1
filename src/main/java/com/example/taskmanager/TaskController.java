package com.example.taskmanager;

import jakarta.annotation.PostConstruct;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.sql.*;
import java.time.Instant;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

@RestController
@RequestMapping("/api")
public class TaskController {

    private static final String DB_URL = "jdbc:sqlite:taskmanager.db";
    private static final String DEFAULT_USER_ID = "00000000-0000-0000-0000-000000000001";
    private static final String DEFAULT_CATEGORY_ID = "00000000-0000-0000-0000-000000000010";

    private static final Set<String> ALLOWED_STATUSES = Set.of("Nové", "Rozpracované", "Dokončené", "Zrušené");
    private static final Set<String> ALLOWED_PRIORITIES = Set.of("Nízka", "Stredná", "Vysoká", "Kritická");

    private final List<String> integrationLogs = new CopyOnWriteArrayList<>();

    public TaskController() {
        initDatabase();
    }

    private Connection getConnection() throws SQLException {
        Connection conn = DriverManager.getConnection(DB_URL);
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("PRAGMA foreign_keys = ON;");
        }
        return conn;
    }

    @PostConstruct
    public final synchronized void initDatabase() {
        try (Connection conn = getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                CREATE TABLE IF NOT EXISTS "user" (
                    id_user VARCHAR(36) PRIMARY KEY,
                    meno VARCHAR(100) NOT NULL,
                    email VARCHAR(150) NOT NULL UNIQUE,
                    heslo_hash VARCHAR(255) NOT NULL,
                    preferencie TEXT
                );
            """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS category (
                    id_category VARCHAR(36) PRIMARY KEY,
                    id_user VARCHAR(36) NOT NULL,
                    nazov VARCHAR(100) NOT NULL,
                    popis TEXT,
                    updated_at VARCHAR(40) NOT NULL,
                    deleted_at VARCHAR(40),
                    last_device_id VARCHAR(64) NOT NULL,
                    pending_sync BOOLEAN NOT NULL DEFAULT 0,
                    FOREIGN KEY (id_user) REFERENCES "user"(id_user)
                );
            """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS task (
                    id_task VARCHAR(36) PRIMARY KEY,
                    id_user VARCHAR(36) NOT NULL,
                    id_category VARCHAR(36) NOT NULL,
                    nazov VARCHAR(200) NOT NULL,
                    popis TEXT,
                    stav VARCHAR(30) NOT NULL CHECK (stav IN ('Nové', 'Rozpracované', 'Dokončené', 'Zrušené')),
                    priorita VARCHAR(20) NOT NULL CHECK (priorita IN ('Nízka', 'Stredná', 'Vysoká', 'Kritická')),
                    termin_dokoncenia VARCHAR(40),
                    updated_at VARCHAR(40) NOT NULL,
                    deleted_at VARCHAR(40),
                    last_device_id VARCHAR(64) NOT NULL,
                    pending_sync BOOLEAN NOT NULL DEFAULT 0,
                    FOREIGN KEY (id_user) REFERENCES "user"(id_user),
                    FOREIGN KEY (id_category) REFERENCES category(id_category)
                );
            """);

            stmt.execute("""
                CREATE TABLE IF NOT EXISTS sync_log (
                    id_log VARCHAR(36) PRIMARY KEY,
                    id_user VARCHAR(36) NOT NULL,
                    entity_type VARCHAR(20) NOT NULL CHECK (entity_type IN ('TASK', 'CATEGORY')),
                    entity_id VARCHAR(36) NOT NULL,
                    device_id VARCHAR(64) NOT NULL,
                    operation VARCHAR(20) NOT NULL CHECK (operation IN ('CREATE', 'UPDATE', 'DELETE', 'CONFLICT_LWW')),
                    sync_status VARCHAR(30) NOT NULL CHECK (sync_status IN ('SYNCED', 'CONFLICT_ARCHIVED', 'FAILED')),
                    loser_snapshot TEXT,
                    synced_at VARCHAR(40) NOT NULL,
                    FOREIGN KEY (id_user) REFERENCES "user"(id_user)
                );
            """);

            try (PreparedStatement psUser = conn.prepareStatement(
                    "INSERT OR IGNORE INTO \"user\" (id_user, meno, email, heslo_hash, preferencie) VALUES (?, ?, ?, ?, ?)")) {
                psUser.setString(1, DEFAULT_USER_ID);
                psUser.setString(2, "Študent EUBA");
                psUser.setString(3, "student@euba.sk");
                psUser.setString(4, "hashed_password_mvp");
                psUser.setString(5, "{\"calendar\":\"Google\",\"email\":\"Outlook\"}");
                psUser.executeUpdate();
            }

            try (PreparedStatement psCat = conn.prepareStatement(
                    "INSERT OR IGNORE INTO category (id_category, id_user, nazov, popis, updated_at, deleted_at, last_device_id, pending_sync) VALUES (?, ?, ?, ?, ?, NULL, ?, 0)")) {
                psCat.setString(1, DEFAULT_CATEGORY_ID);
                psCat.setString(2, DEFAULT_USER_ID);
                psCat.setString(3, "Predvolená kategória");
                psCat.setString(4, "Predvolená kategória študijných zadaní");
                psCat.setString(5, "2026-01-01T00:00:00.000Z");
                psCat.setString(6, "SYSTEM");
                psCat.executeUpdate();
            }

        } catch (SQLException e) {
            throw new RuntimeException("Chyba pri inicializácii SQLite databázy", e);
        }
    }

    @GetMapping("/health")
    public ResponseEntity<?> health() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", "ONLINE");
        body.put("database", "SQLite (taskmanager.db)");
        body.put("serverTime", Instant.now().toString());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/tasks")
    public ResponseEntity<?> validateTaskEndpoint(@RequestBody(required = false) Map<String, Object> payload) {
        if (payload == null || payload.isEmpty()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Chýba telo požiadavky (HTTP 400 Bad Request)"));
        }
        Object nazovObj = payload.get("nazov");
        String nazov = nazovObj == null ? "" : nazovObj.toString().trim();
        if (nazov.isEmpty() || nazov.length() > 200) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Názov zadania musí obsahovať 1 až 200 znakov"));
        }
        Object prioObj = payload.get("priorita");
        if (prioObj != null && !ALLOWED_PRIORITIES.contains(prioObj.toString())) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Neplatná hodnota priority"));
        }
        return ResponseEntity.ok(Map.of("status", "VALID", "nazov", nazov));
    }

    @PostMapping("/sync")
    public synchronized ResponseEntity<?> synchronize(@RequestBody(required = false) SyncRequest request) {
        if (request == null || request.getDeviceId() == null || request.getDeviceId().isBlank()) {
            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                    .body(Map.of("error", "Chýba identifikátor zariadenia (deviceId)"));
        }

        String nowIso = Instant.now().toString();
        List<String> confirmedTaskIds = new ArrayList<>();

        try (Connection conn = getConnection()) {
            conn.setAutoCommit(false);
            try {
                if (request.getCategories() != null) {
                    for (CategoryDTO cat : request.getCategories()) {
                        if (cat.getIdCategory() == null || cat.getNazov() == null || cat.getNazov().isBlank() || cat.getNazov().length() > 100) {
                            conn.rollback();
                            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                                    .body(Map.of("error", "Neplatné údaje kategórie"));
                        }
                        processCategory(conn, request.getDeviceId(), cat, nowIso);
                    }
                }

                if (request.getTasks() != null) {
                    for (TaskDTO task : request.getTasks()) {
                        if (task.getIdTask() == null || task.getNazov() == null || task.getNazov().trim().isEmpty() || task.getNazov().trim().length() > 200) {
                            conn.rollback();
                            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                                    .body(Map.of("error", "Názov zadania musí obsahovať 1 až 200 znakov"));
                        }
                        if (task.getStav() == null || !ALLOWED_STATUSES.contains(task.getStav())) {
                            task.setStav("Nové");
                        }
                        if (task.getPriorita() == null || task.getPriorita().isBlank()) {
                            task.setPriorita("Stredná");
                        } else if (!ALLOWED_PRIORITIES.contains(task.getPriorita())) {
                            conn.rollback();
                            return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                                    .body(Map.of("error", "Neplatná hodnota priority: " + task.getPriorita()));
                        }

                        processTask(conn, request.getDeviceId(), task, nowIso);
                        confirmedTaskIds.add(task.getIdTask());
                    }
                }

                conn.commit();

                SyncResponse response = new SyncResponse();
                response.setHttpStatus(200);
                response.setServerTime(nowIso);
                response.setConfirmedTaskIds(confirmedTaskIds);
                response.setWinningTasks(fetchAllTasks(conn));
                response.setWinningCategories(fetchAllCategories(conn));
                return ResponseEntity.ok(response);

            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        } catch (SQLException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", "Databázová chyba: " + e.getMessage()));
        }
    }

    private void processCategory(Connection conn, String fallbackDevice, CategoryDTO inc, String nowIso) throws SQLException {
        String incDevice = (inc.getLastDeviceId() != null && !inc.getLastDeviceId().isBlank()) ? inc.getLastDeviceId() : fallbackDevice;
        String incUpdated = (inc.getUpdatedAt() != null && !inc.getUpdatedAt().isBlank()) ? inc.getUpdatedAt() : nowIso;

        CategoryDTO existing = findCategoryById(conn, inc.getIdCategory());
        if (existing == null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO category (id_category, id_user, nazov, popis, updated_at, deleted_at, last_device_id, pending_sync) VALUES (?, ?, ?, ?, ?, ?, ?, 0)")) {
                ps.setString(1, inc.getIdCategory());
                ps.setString(2, DEFAULT_USER_ID);
                ps.setString(3, inc.getNazov().trim());
                ps.setString(4, inc.getPopis());
                ps.setString(5, incUpdated);
                ps.setString(6, inc.getDeletedAt());
                ps.setString(7, incDevice);
                ps.executeUpdate();
            }
            insertSyncLog(conn, "CATEGORY", inc.getIdCategory(), incDevice, "CREATE", "SYNCED", null, nowIso);
        } else {
            boolean incomingWins = compareLWW(incUpdated, incDevice, existing.getUpdatedAt(), existing.getLastDeviceId());
            boolean isDifferentDevice = !Objects.equals(existing.getLastDeviceId(), incDevice);

            if (incomingWins) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE category SET nazov = ?, popis = ?, updated_at = ?, deleted_at = ?, last_device_id = ?, pending_sync = 0 WHERE id_category = ?")) {
                    ps.setString(1, inc.getNazov().trim());
                    ps.setString(2, inc.getPopis());
                    ps.setString(3, incUpdated);
                    ps.setString(4, inc.getDeletedAt());
                    ps.setString(5, incDevice);
                    ps.setString(6, inc.getIdCategory());
                    ps.executeUpdate();
                }
                if (isDifferentDevice) {
                    insertSyncLog(conn, "CATEGORY", inc.getIdCategory(), incDevice, "CONFLICT_LWW", "CONFLICT_ARCHIVED", categoryToJson(existing), nowIso);
                } else {
                    String op = inc.getDeletedAt() != null ? "DELETE" : "UPDATE";
                    insertSyncLog(conn, "CATEGORY", inc.getIdCategory(), incDevice, op, "SYNCED", null, nowIso);
                }
            } else {
                insertSyncLog(conn, "CATEGORY", inc.getIdCategory(), incDevice, "CONFLICT_LWW", "CONFLICT_ARCHIVED", categoryToJson(inc), nowIso);
            }
        }
    }

    private void processTask(Connection conn, String fallbackDevice, TaskDTO inc, String nowIso) throws SQLException {
        String incDevice = (inc.getLastDeviceId() != null && !inc.getLastDeviceId().isBlank()) ? inc.getLastDeviceId() : fallbackDevice;
        String incUpdated = (inc.getUpdatedAt() != null && !inc.getUpdatedAt().isBlank()) ? inc.getUpdatedAt() : nowIso;
        String catId = (inc.getIdCategory() != null && findCategoryById(conn, inc.getIdCategory()) != null)
                ? inc.getIdCategory()
                : DEFAULT_CATEGORY_ID;

        TaskDTO existing = findTaskById(conn, inc.getIdTask());
        if (existing == null) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO task (id_task, id_user, id_category, nazov, popis, stav, priorita, termin_dokoncenia, updated_at, deleted_at, last_device_id, pending_sync) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, 0)")) {
                ps.setString(1, inc.getIdTask());
                ps.setString(2, DEFAULT_USER_ID);
                ps.setString(3, catId);
                ps.setString(4, inc.getNazov().trim());
                ps.setString(5, inc.getPopis());
                ps.setString(6, inc.getStav());
                ps.setString(7, inc.getPriorita());
                ps.setString(8, inc.getTerminDokoncenia());
                ps.setString(9, incUpdated);
                ps.setString(10, inc.getDeletedAt());
                ps.setString(11, incDevice);
                ps.executeUpdate();
            }
            String op = inc.getDeletedAt() != null ? "DELETE" : "CREATE";
            insertSyncLog(conn, "TASK", inc.getIdTask(), incDevice, op, "SYNCED", null, nowIso);
            triggerExternalAdapterIfNeeded(inc, op);
        } else {
            boolean incomingWins = compareLWW(incUpdated, incDevice, existing.getUpdatedAt(), existing.getLastDeviceId());
            boolean isDifferentDevice = !Objects.equals(existing.getLastDeviceId(), incDevice);

            if (incomingWins) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE task SET id_category = ?, nazov = ?, popis = ?, stav = ?, priorita = ?, termin_dokoncenia = ?, updated_at = ?, deleted_at = ?, last_device_id = ?, pending_sync = 0 WHERE id_task = ?")) {
                    ps.setString(1, catId);
                    ps.setString(2, inc.getNazov().trim());
                    ps.setString(3, inc.getPopis());
                    ps.setString(4, inc.getStav());
                    ps.setString(5, inc.getPriorita());
                    ps.setString(6, inc.getTerminDokoncenia());
                    ps.setString(7, incUpdated);
                    ps.setString(8, inc.getDeletedAt());
                    ps.setString(9, incDevice);
                    ps.setString(10, inc.getIdTask());
                    ps.executeUpdate();
                }

                String op = inc.getDeletedAt() != null ? "DELETE" : "UPDATE";
                if (isDifferentDevice) {
                    insertSyncLog(conn, "TASK", inc.getIdTask(), incDevice, "CONFLICT_LWW", "CONFLICT_ARCHIVED", taskToJson(existing), nowIso);
                } else {
                    insertSyncLog(conn, "TASK", inc.getIdTask(), incDevice, op, "SYNCED", null, nowIso);
                }
                triggerExternalAdapterIfNeeded(inc, op);
            } else {
                insertSyncLog(conn, "TASK", inc.getIdTask(), incDevice, "CONFLICT_LWW", "CONFLICT_ARCHIVED", taskToJson(inc), nowIso);
            }
        }
    }

    public boolean compareLWW(String incUpdated, String incDevice, String extUpdated, String extDevice) {
        String u1 = incUpdated == null ? "" : incUpdated;
        String u2 = extUpdated == null ? "" : extUpdated;
        int cmp = u1.compareTo(u2);
        if (cmp != 0) {
            return cmp > 0;
        }
        String d1 = incDevice == null ? "" : incDevice;
        String d2 = extDevice == null ? "" : extDevice;
        return d1.compareTo(d2) >= 0;
    }

    public void triggerExternalAdapterIfNeeded(TaskDTO task, String operation) {
        if (task.getDeletedAt() == null && task.getTerminDokoncenia() != null && !task.getTerminDokoncenia().isBlank()) {
            String time = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss"));
            String msg = String.format("[%s] AC.05 -> CalDAV (Google Calendar) & SMTP (MS Outlook): Udalosť '%s' s termínom %s odoslaná.",
                    time, task.getNazov(), task.getTerminDokoncenia());
            integrationLogs.add(0, msg);
            if (integrationLogs.size() > 30) {
                integrationLogs.remove(integrationLogs.size() - 1);
            }
        }
    }

    @GetMapping("/state")
    public ResponseEntity<ServerStateResponse> getState() {
        try (Connection conn = getConnection()) {
            ServerStateResponse state = new ServerStateResponse();
            state.setTasks(fetchAllTasks(conn));
            state.setCategories(fetchAllCategories(conn));
            state.setSyncLogs(fetchRecentSyncLogs(conn));
            state.setIntegrationLogs(new ArrayList<>(integrationLogs));
            return ResponseEntity.ok(state);
        } catch (SQLException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).build();
        }
    }

    @PostMapping("/reset")
    public synchronized ResponseEntity<?> resetData() {
        try (Connection conn = getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("DELETE FROM task;");
            stmt.executeUpdate("DELETE FROM sync_log;");
            stmt.executeUpdate("DELETE FROM category WHERE id_category <> '" + DEFAULT_CATEGORY_ID + "';");
            integrationLogs.clear();
            return ResponseEntity.ok(Map.of("status", "RESET_OK"));
        } catch (SQLException e) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(Map.of("error", e.getMessage()));
        }
    }

    private TaskDTO findTaskById(Connection conn, String idTask) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM task WHERE id_task = ?")) {
            ps.setString(1, idTask);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapTask(rs);
                }
            }
        }
        return null;
    }

    private CategoryDTO findCategoryById(Connection conn, String idCategory) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM category WHERE id_category = ?")) {
            ps.setString(1, idCategory);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    return mapCategory(rs);
                }
            }
        }
        return null;
    }

    private List<TaskDTO> fetchAllTasks(Connection conn) throws SQLException {
        List<TaskDTO> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM task ORDER BY updated_at DESC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapTask(rs));
            }
        }
        return list;
    }

    private List<CategoryDTO> fetchAllCategories(Connection conn) throws SQLException {
        List<CategoryDTO> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM category ORDER BY updated_at ASC");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                list.add(mapCategory(rs));
            }
        }
        return list;
    }

    private List<SyncLogDTO> fetchRecentSyncLogs(Connection conn) throws SQLException {
        List<SyncLogDTO> list = new ArrayList<>();
        try (PreparedStatement ps = conn.prepareStatement("SELECT * FROM sync_log ORDER BY rowid DESC LIMIT 50");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                SyncLogDTO dto = new SyncLogDTO();
                dto.setIdLog(rs.getString("id_log"));
                dto.setEntityType(rs.getString("entity_type"));
                dto.setEntityId(rs.getString("entity_id"));
                dto.setDeviceId(rs.getString("device_id"));
                dto.setOperation(rs.getString("operation"));
                dto.setSyncStatus(rs.getString("sync_status"));
                dto.setLoserSnapshot(rs.getString("loser_snapshot"));
                dto.setSyncedAt(rs.getString("synced_at"));
                list.add(dto);
            }
        }
        return list;
    }

    private void insertSyncLog(Connection conn, String entityType, String entityId, String deviceId,
                               String operation, String syncStatus, String loserSnapshot, String syncedAt) throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(
                "INSERT INTO sync_log (id_log, id_user, entity_type, entity_id, device_id, operation, sync_status, loser_snapshot, synced_at) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, UUID.randomUUID().toString());
            ps.setString(2, DEFAULT_USER_ID);
            ps.setString(3, entityType);
            ps.setString(4, entityId);
            ps.setString(5, deviceId);
            ps.setString(6, operation);
            ps.setString(7, syncStatus);
            ps.setString(8, loserSnapshot);
            ps.setString(9, syncedAt);
            ps.executeUpdate();
        }
    }

    private TaskDTO mapTask(ResultSet rs) throws SQLException {
        TaskDTO dto = new TaskDTO();
        dto.setIdTask(rs.getString("id_task"));
        dto.setIdCategory(rs.getString("id_category"));
        dto.setNazov(rs.getString("nazov"));
        dto.setPopis(rs.getString("popis"));
        dto.setStav(rs.getString("stav"));
        dto.setPriorita(rs.getString("priorita"));
        dto.setTerminDokoncenia(rs.getString("termin_dokoncenia"));
        dto.setUpdatedAt(rs.getString("updated_at"));
        dto.setDeletedAt(rs.getString("deleted_at"));
        dto.setLastDeviceId(rs.getString("last_device_id"));
        dto.setPendingSync(rs.getBoolean("pending_sync"));
        return dto;
    }

    private CategoryDTO mapCategory(ResultSet rs) throws SQLException {
        CategoryDTO dto = new CategoryDTO();
        dto.setIdCategory(rs.getString("id_category"));
        dto.setNazov(rs.getString("nazov"));
        dto.setPopis(rs.getString("popis"));
        dto.setUpdatedAt(rs.getString("updated_at"));
        dto.setDeletedAt(rs.getString("deleted_at"));
        dto.setLastDeviceId(rs.getString("last_device_id"));
        dto.setPendingSync(rs.getBoolean("pending_sync"));
        return dto;
    }

    private String taskToJson(TaskDTO t) {
        return String.format(
                "{\"idTask\":\"%s\",\"nazov\":\"%s\",\"stav\":\"%s\",\"priorita\":\"%s\",\"updatedAt\":\"%s\",\"lastDeviceId\":\"%s\"}",
                escapeJson(t.getIdTask()), escapeJson(t.getNazov()), escapeJson(t.getStav()),
                escapeJson(t.getPriorita()), escapeJson(t.getUpdatedAt()), escapeJson(t.getLastDeviceId())
        );
    }

    private String categoryToJson(CategoryDTO c) {
        return String.format(
                "{\"idCategory\":\"%s\",\"nazov\":\"%s\",\"updatedAt\":\"%s\",\"lastDeviceId\":\"%s\"}",
                escapeJson(c.getIdCategory()), escapeJson(c.getNazov()),
                escapeJson(c.getUpdatedAt()), escapeJson(c.getLastDeviceId())
        );
    }

    private String escapeJson(String val) {
        if (val == null) return "";
        return val.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    // ==================== DTO TRIEDY ====================

    public static class SyncRequest {
        private String deviceId;
        private String lastSync;
        private List<TaskDTO> tasks;
        private List<CategoryDTO> categories;

        public String getDeviceId() { return deviceId; }
        public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
        public String getLastSync() { return lastSync; }
        public void setLastSync(String lastSync) { this.lastSync = lastSync; }
        public List<TaskDTO> getTasks() { return tasks; }
        public void setTasks(List<TaskDTO> tasks) { this.tasks = tasks; }
        public List<CategoryDTO> getCategories() { return categories; }
        public void setCategories(List<CategoryDTO> categories) { this.categories = categories; }
    }

    public static class SyncResponse {
        private int httpStatus;
        private String serverTime;
        private List<String> confirmedTaskIds;
        private List<TaskDTO> winningTasks;
        private List<CategoryDTO> winningCategories;

        public int getHttpStatus() { return httpStatus; }
        public void setHttpStatus(int httpStatus) { this.httpStatus = httpStatus; }
        public String getServerTime() { return serverTime; }
        public void setServerTime(String serverTime) { this.serverTime = serverTime; }
        public List<String> getConfirmedTaskIds() { return confirmedTaskIds; }
        public void setConfirmedTaskIds(List<String> confirmedTaskIds) { this.confirmedTaskIds = confirmedTaskIds; }
        public List<TaskDTO> getWinningTasks() { return winningTasks; }
        public void setWinningTasks(List<TaskDTO> winningTasks) { this.winningTasks = winningTasks; }
        public List<CategoryDTO> getWinningCategories() { return winningCategories; }
        public void setWinningCategories(List<CategoryDTO> winningCategories) { this.winningCategories = winningCategories; }
    }

    public static class ServerStateResponse {
        private List<TaskDTO> tasks;
        private List<CategoryDTO> categories;
        private List<SyncLogDTO> syncLogs;
        private List<String> integrationLogs;

        public List<TaskDTO> getTasks() { return tasks; }
        public void setTasks(List<TaskDTO> tasks) { this.tasks = tasks; }
        public List<CategoryDTO> getCategories() { return categories; }
        public void setCategories(List<CategoryDTO> categories) { this.categories = categories; }
        public List<SyncLogDTO> getSyncLogs() { return syncLogs; }
        public void setSyncLogs(List<SyncLogDTO> syncLogs) { this.syncLogs = syncLogs; }
        public List<String> getIntegrationLogs() { return integrationLogs; }
        public void setIntegrationLogs(List<String> integrationLogs) { this.integrationLogs = integrationLogs; }
    }

    public static class TaskDTO {
        private String idTask;
        private String idCategory;
        private String nazov;
        private String popis;
        private String stav;
        private String priorita;
        private String terminDokoncenia;
        private String updatedAt;
        private String deletedAt;
        private String lastDeviceId;
        private boolean pendingSync;

        public String getIdTask() { return idTask; }
        public void setIdTask(String idTask) { this.idTask = idTask; }
        public String getIdCategory() { return idCategory; }
        public void setIdCategory(String idCategory) { this.idCategory = idCategory; }
        public String getNazov() { return nazov; }
        public void setNazov(String nazov) { this.nazov = nazov; }
        public String getPopis() { return popis; }
        public void setPopis(String popis) { this.popis = popis; }
        public String getStav() { return stav; }
        public void setStav(String stav) { this.stav = stav; }
        public String getPriorita() { return priorita; }
        public void setPriorita(String priorita) { this.priorita = priorita; }
        public String getTerminDokoncenia() { return terminDokoncenia; }
        public void setTerminDokoncenia(String terminDokoncenia) { this.terminDokoncenia = terminDokoncenia; }
        public String getUpdatedAt() { return updatedAt; }
        public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
        public String getDeletedAt() { return deletedAt; }
        public void setDeletedAt(String deletedAt) { this.deletedAt = deletedAt; }
        public String getLastDeviceId() { return lastDeviceId; }
        public void setLastDeviceId(String lastDeviceId) { this.lastDeviceId = lastDeviceId; }
        public boolean isPendingSync() { return pendingSync; }
        public void setPendingSync(boolean pendingSync) { this.pendingSync = pendingSync; }
    }

    public static class CategoryDTO {
        private String idCategory;
        private String nazov;
        private String popis;
        private String updatedAt;
        private String deletedAt;
        private String lastDeviceId;
        private boolean pendingSync;

        public String getIdCategory() { return idCategory; }
        public void setIdCategory(String idCategory) { this.idCategory = idCategory; }
        public String getNazov() { return nazov; }
        public void setNazov(String nazov) { this.nazov = nazov; }
        public String getPopis() { return popis; }
        public void setPopis(String popis) { this.popis = popis; }
        public String getUpdatedAt() { return updatedAt; }
        public void setUpdatedAt(String updatedAt) { this.updatedAt = updatedAt; }
        public String getDeletedAt() { return deletedAt; }
        public void setDeletedAt(String deletedAt) { this.deletedAt = deletedAt; }
        public String getLastDeviceId() { return lastDeviceId; }
        public void setLastDeviceId(String lastDeviceId) { this.lastDeviceId = lastDeviceId; }
        public boolean isPendingSync() { return pendingSync; }
        public void setPendingSync(boolean pendingSync) { this.pendingSync = pendingSync; }
    }

    public static class SyncLogDTO {
        private String idLog;
        private String entityType;
        private String entityId;
        private String deviceId;
        private String operation;
        private String syncStatus;
        private String loserSnapshot;
        private String syncedAt;

        public String getIdLog() { return idLog; }
        public void setIdLog(String idLog) { this.idLog = idLog; }
        public String getEntityType() { return entityType; }
        public void setEntityType(String entityType) { this.entityType = entityType; }
        public String getEntityId() { return entityId; }
        public void setEntityId(String entityId) { this.entityId = entityId; }
        public String getDeviceId() { return deviceId; }
        public void setDeviceId(String deviceId) { this.deviceId = deviceId; }
        public String getOperation() { return operation; }
        public void setOperation(String operation) { this.operation = operation; }
        public String getSyncStatus() { return syncStatus; }
        public void setSyncStatus(String syncStatus) { this.syncStatus = syncStatus; }
        public String getLoserSnapshot() { return loserSnapshot; }
        public void setLoserSnapshot(String loserSnapshot) { this.loserSnapshot = loserSnapshot; }
        public String getSyncedAt() { return syncedAt; }
        public void setSyncedAt(String syncedAt) { this.syncedAt = syncedAt; }
    }
}
