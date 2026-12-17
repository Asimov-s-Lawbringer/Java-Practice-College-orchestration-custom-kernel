package college.schedule;

import college.schedule.ScheduleAlgorithm.*;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.javalin.Javalin;
import io.javalin.http.Context;
import io.javalin.http.UploadedFile;
import org.apache.poi.ss.usermodel.*;

import java.io.InputStream;
import java.time.LocalDate;
import java.time.LocalTime;
import java.util.*;
import java.util.concurrent.*;

/**
 * HTTP-сервер расписания (Javalin 6 + Apache POI 5 + Jackson).
 *
 * <pre>
 * POST /api/schedule/generate      multipart/form-data
 *      file       (обязательно)  — xlsx по шаблону «Шаблон_импорта_расписания.xlsx»
 *      weeks      (необязательно) — число недель семестра, по умолчанию 16
 *      startDate  (необязательно) — yyyy-MM-dd, любая дата первой недели
 * GET  /api/health                 → {"ok":true}
 *
 * Ответ (всегда JSON): {"status":"SUCCESS|PARTIAL|ERROR", "errors":[...], "schedule":[...]}
 * HTTP: 200 — расписание получено (SUCCESS/PARTIAL); 400 — нет файла/не xlsx/плохие параметры;
 *       422 — файл прочитан, но непригоден (нет листов/пустые обязательные листы); 500 — внутренняя ошибка;
 *       504 — не уложились в минуту.
 * </pre>
 *
 * Зависимости (Maven): io.javalin:javalin:6.x, org.apache.poi:poi-ooxml:5.x,
 * com.fasterxml.jackson.core:jackson-databind:2.17+, org.slf4j:slf4j-simple:2.x. Java 17+.
 * Запуск: переменная окружения PORT (по умолчанию 8080).
 *
 * Имена полей ответа — это record-ы {@link Lesson} и {@link ScheduleError};
 * при правках Контракта v2 меняйте их в одном месте (в алгоритме).
 */
public final class ScheduleServer {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ExecutorService POOL = Executors.newFixedThreadPool(2);
    /** POST живёт максимум минуту → алгоритму даём меньше, остальное — разбор Excel и сериализация. */
    private static final long HARD_TIMEOUT_SEC = 55;

    public static void main(String[] args) {
        int port = Integer.parseInt(System.getenv().getOrDefault("PORT", "8080"));
        Javalin app = Javalin.create(cfg -> {
            cfg.http.maxRequestSize = 20L * 1024 * 1024;
            cfg.bundledPlugins.enableCors(cors -> cors.addRule(rule -> rule.anyHost()));
        });
        app.get("/api/health", ctx -> respond(ctx, 200, Map.of("ok", true)));
        app.post("/api/schedule/generate", ScheduleServer::generate);
        app.exception(Exception.class, (e, ctx) -> respond(ctx, 500, failure("Внутренняя ошибка сервера: " + e)));
        app.start(port);
    }

    // ------------------------------------------------------------------ обработчик

    private static void generate(Context ctx) throws Exception {
        UploadedFile file = ctx.uploadedFile("file");
        if (file == null) {
            respond(ctx, 400, failure("В запросе нет файла: ожидается multipart-поле «file» с .xlsx."));
            return;
        }
        String name = file.filename() == null ? "" : file.filename().toLowerCase(Locale.ROOT);
        if (!name.endsWith(".xlsx")) {
            respond(ctx, 400, failure("Ожидается файл формата .xlsx, получено: «" + file.filename() + "»."));
            return;
        }
        Options opt = Options.defaults();
        try {
            String w = ctx.formParam("weeks");
            if (w != null && !w.isBlank()) opt = opt.withWeeks(Integer.parseInt(w.trim()));
            String sd = ctx.formParam("startDate");
            if (sd != null && !sd.isBlank()) opt = opt.withStartDate(LocalDate.parse(sd.trim()));
        } catch (RuntimeException e) {
            respond(ctx, 400, failure("Неверные параметры weeks/startDate: " + e.getMessage()));
            return;
        }

        byte[] bytes;
        try (InputStream in = file.content()) {
            bytes = in.readAllBytes();
        }
        final Options options = opt;
        Future<ScheduleResult> fut = POOL.submit(() -> {
            ExcelParser.Parsed parsed = ExcelParser.parse(bytes);
            if (parsed.input == null) return new ScheduleResult(Status.ERROR, parsed.issues, List.of());
            ScheduleResult r = new ScheduleAlgorithm().generate(parsed.input, options);
            if (parsed.issues.isEmpty()) return r;
            List<ScheduleError> all = new ArrayList<>(parsed.issues);
            all.addAll(r.errors());
            all.sort(Comparator.comparingInt(e -> e.severity().ordinal()));
            return new ScheduleResult(r.status(), all, r.schedule());
        });
        try {
            ScheduleResult r = fut.get(HARD_TIMEOUT_SEC, TimeUnit.SECONDS);
            respond(ctx, r.status() == Status.ERROR ? 422 : 200, r);
        } catch (TimeoutException te) {
            fut.cancel(true);
            respond(ctx, 504, failure("Превышено время обработки (минута). Уменьшите объём данных."));
        } catch (ExecutionException ee) {
            respond(ctx, 500, failure("Ошибка обработки файла: " + ee.getCause()));
        }
    }

    private static ScheduleResult failure(String msg) {
        return new ScheduleResult(Status.ERROR, List.of(new ScheduleError(Severity.ERROR, ErrorCode.INPUT_INVALID,
                msg, null, null, null, null, null, null, null, null, null)), List.of());
    }

    private static void respond(Context ctx, int status, Object body) {
        try {
            ctx.status(status).contentType("application/json; charset=utf-8").result(JSON.writeValueAsString(body));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    // ================================================================== ПАРСЕР EXCEL

    /** Читает xlsx по шаблону; колонки ищет по заголовкам, поэтому порядок колонок не важен. */
    static final class ExcelParser {

        static final class Parsed {
            ScheduleInput input;                       // null → файл непригоден
            final List<ScheduleError> issues = new ArrayList<>();
        }

        private final Parsed out = new Parsed();
        private final DataFormatter fmt = new DataFormatter(new Locale("ru"));
        private FormulaEvaluator eval;

        static Parsed parse(byte[] bytes) {
            ExcelParser p = new ExcelParser();
            try (Workbook wb = WorkbookFactory.create(new java.io.ByteArrayInputStream(bytes))) {
                p.eval = wb.getCreationHelper().createFormulaEvaluator();
                p.read(wb);
            } catch (Exception e) {
                p.out.issues.add(new ScheduleError(Severity.ERROR, ErrorCode.INPUT_INVALID,
                        "Не удалось прочитать файл как xlsx: " + e.getMessage(), null, null, null, null, null, null, null, null, null));
            }
            return p.out;
        }

        private void problem(String sheet, int row, String msg) {
            out.issues.add(new ScheduleError(Severity.WARNING, ErrorCode.INPUT_INVALID, msg,
                    null, null, null, null, null, null, null, sheet, row > 0 ? row : null));
        }

        /** Строки листа: заголовок ищется в первых 5 строках по первому ожидаемому имени колонки. */
        private final class Table {
            final Sheet sheet;
            final Map<String, Integer> cols = new HashMap<>();
            int headerRow = -1;

            Table(Sheet sheet, String firstHeader) {
                this.sheet = sheet;
                for (int r = 0; r <= Math.min(5, sheet.getLastRowNum()); r++) {
                    Row row = sheet.getRow(r);
                    if (row == null) continue;
                    for (Cell c : row) {
                        if (norm(str(c)).equals(norm(firstHeader))) { headerRow = r; break; }
                    }
                    if (headerRow >= 0) {
                        for (Cell c : row) cols.put(norm(str(c)), c.getColumnIndex());
                        break;
                    }
                }
            }

            boolean ok() { return headerRow >= 0; }

            Cell cell(Row row, String header) {
                Integer i = cols.get(norm(header));
                return i == null ? null : row.getCell(i);
            }

            List<Row> rows() {
                List<Row> r = new ArrayList<>();
                for (int i = headerRow + 1; i <= sheet.getLastRowNum(); i++) {
                    Row row = sheet.getRow(i);
                    if (row != null && !blank(row)) r.add(row);
                }
                return r;
            }

            private boolean blank(Row row) {
                for (Cell c : row) if (!str(c).isEmpty()) return false;
                return true;
            }
        }

        private static String norm(String s) { return s == null ? "" : s.trim().toLowerCase(Locale.ROOT).replace('ё', 'е'); }

        private String str(Cell c) {
            if (c == null) return "";
            try {
                return fmt.formatCellValue(c, eval).trim();
            } catch (RuntimeException e) {
                return "";
            }
        }

        private String strOrNull(Cell c) {
            String s = str(c);
            return s.isEmpty() ? null : s;
        }

        private int intOf(Cell c) {
            if (c == null) return 0;
            try {
                if (c.getCellType() == CellType.NUMERIC) return (int) Math.round(c.getNumericCellValue());
                String s = str(c).replace(',', '.');
                return s.isEmpty() ? 0 : (int) Math.round(Double.parseDouble(s));
            } catch (RuntimeException e) {
                return 0;
            }
        }

        private LocalTime timeOf(Cell c) {
            if (c == null) return null;
            try {
                if (c.getCellType() == CellType.NUMERIC) {
                    if (DateUtil.isCellDateFormatted(c)) return c.getLocalDateTimeCellValue().toLocalTime().withSecond(0).withNano(0);
                    long mins = Math.round(c.getNumericCellValue() * 24 * 60);
                    return LocalTime.of((int) (mins / 60) % 24, (int) (mins % 60));
                }
                String s = str(c);
                if (s.isEmpty()) return null;
                String[] p = s.split("[:.]");
                return LocalTime.of(Integer.parseInt(p[0].trim()), p.length > 1 ? Integer.parseInt(p[1].trim()) : 0);
            } catch (RuntimeException e) {
                return null;
            }
        }

        private Table table(Workbook wb, String sheetName, String firstHeader, boolean required) {
            Sheet s = wb.getSheet(sheetName);
            if (s == null) {
                if (required) out.issues.add(new ScheduleError(Severity.ERROR, ErrorCode.INPUT_EMPTY,
                        "В файле нет обязательного листа «" + sheetName + "».", null, null, null, null, null, null, null, sheetName, null));
                return null;
            }
            Table t = new Table(s, firstHeader);
            if (!t.ok()) {
                if (required) out.issues.add(new ScheduleError(Severity.ERROR, ErrorCode.INPUT_EMPTY,
                        "На листе «" + sheetName + "» не найден заголовок «" + firstHeader + "».", null, null, null, null, null, null, null, sheetName, null));
                return null;
            }
            return t;
        }

        private static final Map<String, Integer> DAYS = Map.of("понедельник", 1, "вторник", 2, "среда", 3, "четверг", 4,
                "пятница", 5, "суббота", 6, "пн", 1, "вт", 2, "ср", 3, "чт", 4);

        void read(Workbook wb) {
            Table tSlots = table(wb, "Время пар", "№ пары", true);
            Table tGroups = table(wb, "Группы", "Группа", true);
            Table tSub = table(wb, "Подгруппы", "Группа", false);
            Table tSubj = table(wb, "Предметы", "Предмет", true);
            Table tTeach = table(wb, "Преподаватели", "ФИО", true);
            Table tRooms = table(wb, "Аудитории", "Аудитория", true);
            Table tLoad = table(wb, "Учебная нагрузка", "Курс", true);
            Table tAssign = table(wb, "Распределение преподавателей", "Группа", true);
            Table tAvail = table(wb, "Доступность преподавателей", "Преподаватель", true);
            Table tRules = table(wb, "Индивидуальные правила", "Тип объекта", false);
            Table tCourse = table(wb, "Правила курсов", "Курс", false);
            if (out.issues.stream().anyMatch(e -> e.severity() == Severity.ERROR)) return;

            String sh = "Время пар";
            List<TimeSlot> slots = new ArrayList<>();
            for (Row r : tSlots.rows()) {
                int n = intOf(tSlots.cell(r, "№ пары"));
                LocalTime s = timeOf(tSlots.cell(r, "Начало")), e = timeOf(tSlots.cell(r, "Конец"));
                if (n <= 0 || s == null || e == null) { problem(sh, r.getRowNum() + 1, "Некорректная строка времени пары — пропущена."); continue; }
                slots.add(new TimeSlot(n, s, e));
            }
            List<Group> groups = new ArrayList<>();
            for (Row r : tGroups.rows())
                groups.add(new Group(str(tGroups.cell(r, "Группа")), intOf(tGroups.cell(r, "Курс")), str(tGroups.cell(r, "Направление")),
                        intOf(tGroups.cell(r, "Кол-во человек")), r.getRowNum() + 1));
            List<Subgroup> subs = new ArrayList<>();
            if (tSub != null) for (Row r : tSub.rows())
                subs.add(new Subgroup(str(tSub.cell(r, "Группа")), str(tSub.cell(r, "Предмет")), str(tSub.cell(r, "Подгруппа")),
                        intOf(tSub.cell(r, "Кол-во человек")), r.getRowNum() + 1));
            List<Subject> subjects = new ArrayList<>();
            for (Row r : tSubj.rows())
                subjects.add(new Subject(str(tSubj.cell(r, "Предмет")), str(tSubj.cell(r, "Тип аудитории")), r.getRowNum() + 1));
            List<String> teachers = new ArrayList<>();
            for (Row r : tTeach.rows()) teachers.add(str(tTeach.cell(r, "ФИО")));
            List<Room> rooms = new ArrayList<>();
            for (Row r : tRooms.rows())
                rooms.add(new Room(str(tRooms.cell(r, "Аудитория")), intOf(tRooms.cell(r, "Вместимость")),
                        str(tRooms.cell(r, "Тип аудитории")), r.getRowNum() + 1));
            List<Workload> loads = new ArrayList<>();
            for (Row r : tLoad.rows())
                loads.add(new Workload(intOf(tLoad.cell(r, "Курс")), str(tLoad.cell(r, "Предмет")),
                        intOf(tLoad.cell(r, "Академических часов в неделю")), r.getRowNum() + 1));
            List<Assignment> assigns = new ArrayList<>();
            for (Row r : tAssign.rows())
                assigns.add(new Assignment(str(tAssign.cell(r, "Группа")), str(tAssign.cell(r, "Предмет")),
                        strOrNull(tAssign.cell(r, "Подгруппа")), strOrNull(tAssign.cell(r, "Преподаватель")),
                        strOrNull(tAssign.cell(r, "Метка объединения")), r.getRowNum() + 1));

            List<Availability> avail = new ArrayList<>();
            sh = "Доступность преподавателей";
            for (Row r : tAvail.rows()) {
                String dayStr = norm(str(tAvail.cell(r, "День недели")));
                Integer day = dayStr.isEmpty() ? null : DAYS.get(dayStr);
                if (!dayStr.isEmpty() && day == null) { problem(sh, r.getRowNum() + 1, "День недели «" + dayStr + "» не распознан — строка пропущена."); continue; }
                AvailabilityType type = availType(norm(str(tAvail.cell(r, "Тип ограничения"))));
                if (type == null) { problem(sh, r.getRowNum() + 1, "Тип ограничения не распознан — строка пропущена."); continue; }
                avail.add(new Availability(str(tAvail.cell(r, "Преподаватель")), day, timeOf(tAvail.cell(r, "Начало")),
                        timeOf(tAvail.cell(r, "Конец")), type, r.getRowNum() + 1));
            }

            List<Rule> rules = new ArrayList<>();
            if (tRules != null) for (Row r : tRules.rows()) {
                ObjectType ot = objType(norm(str(tRules.cell(r, "Тип объекта"))));
                if (ot == null) { problem("Индивидуальные правила", r.getRowNum() + 1, "Тип объекта не распознан — правило пропущено."); continue; }
                rules.add(new Rule(ot, str(tRules.cell(r, "Объект")), str(tRules.cell(r, "Код правила")),
                        str(tRules.cell(r, "Значение")), yes(str(tRules.cell(r, "Строгое"))), r.getRowNum() + 1));
            }
            if (tCourse != null) for (Row r : tCourse.rows()) {
                rules.add(new Rule(ObjectType.COURSE, str(tCourse.cell(r, "Курс")), str(tCourse.cell(r, "Код правила")),
                        str(tCourse.cell(r, "Значение")), yes(str(tCourse.cell(r, "Строгое"))), r.getRowNum() + 1));
            }
            out.input = new ScheduleInput(slots, groups, subs, subjects, teachers, rooms, loads, assigns, avail, rules);
        }

        private static boolean yes(String s) {
            String v = s.trim().toLowerCase(Locale.ROOT);
            return v.equals("да") || v.equals("yes") || v.equals("true") || v.equals("1");
        }

        private static AvailabilityType availType(String v) {
            return switch (v) {
                case "доступен" -> AvailabilityType.AVAILABLE;
                case "недоступен" -> AvailabilityType.UNAVAILABLE;
                case "предпочтительно" -> AvailabilityType.PREFERRED;
                case "нежелательно" -> AvailabilityType.UNDESIRABLE;
                default -> null;
            };
        }

        private static ObjectType objType(String v) {
            return switch (v) {
                case "группа" -> ObjectType.GROUP;
                case "преподаватель" -> ObjectType.TEACHER;
                case "аудитория" -> ObjectType.ROOM;
                case "предмет" -> ObjectType.SUBJECT;
                default -> null;
            };
        }
    }
}
