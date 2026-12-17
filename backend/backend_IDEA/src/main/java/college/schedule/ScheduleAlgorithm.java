package college.schedule;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.TemporalAdjusters;
import java.util.*;

/**
 * Жадный алгоритм составления расписания колледжа на семестр.
 *
 * <h2>Идея</h2>
 * Алгоритм идёт <b>неделя → день → группа → пара (слот)</b>. В каждой неделе он добавляет к «долгу» каждого
 * урока недельную нагрузку (академические часы), затем день за днём и группа за группой расставляет пары
 * в ближайшие свободные слоты, пока нагрузка не закончится. Нехватка ресурсов не приводит к молчаливому
 * пропуску: каждая проблема попадает в {@link ScheduleResult#errors()} с указанием
 * преподавателя / группы / предмета / строки таблицы.
 *
 * <h2>Жёсткие ограничения (инварианты результата — на них пишутся тесты)</h2>
 * <ol>
 *   <li><b>H1.</b> Одна аудитория не занята двумя уроками в один (неделя, день, пара).</li>
 *   <li><b>H2.</b> Один преподаватель не ведёт два урока в один (неделя, день, пара).</li>
 *   <li><b>H3.</b> Одна группа не имеет двух уроков в один (неделя, день, пара). Подгруппы одной
 *       группы по одному предмету идут <i>параллельно</i> (одна пара, разные преподаватели и аудитории).</li>
 *   <li><b>H4.</b> Урок стоит только в то время, когда преподаватель доступен (лист «Доступность
 *       преподавателей»; «Недоступен» вычитается; если есть строки «Доступен»/«Предпочтительно», то вне них
 *       преподаватель недоступен; нет строк вообще — доступен всегда).</li>
 *   <li><b>H5.</b> Тип аудитории совпадает с типом предмета (лист «Предметы»), если нет
 *       {@code required_room}. Вместимость учитывается; при невозможности соблюсти — лишь предупреждение
 *       {@link ErrorCode#CAPACITY_EXCEEDED}.</li>
 *   <li><b>H6.</b> Правила с флагом «Строгое = Да» (кроме {@code no_gaps}) не нарушаются никогда.</li>
 *   <li><b>H7.</b> Уроки ставятся только в {@link Options#workingDays()} и в слоты из листа «Время пар».</li>
 *   <li><b>H8.</b> Количество пар предмета за семестр ≤ нагрузке: {@code weeks * hoursPerWeek / academicHoursPerPair}
 *       (с накоплением дробной части: 1 ак.ч в неделю = одна пара раз в две недели).</li>
 * </ol>
 *
 * <h2>Мягкие цели</h2>
 * Без «окон» у групп и преподавателей ({@code no_gaps}); равномерное распределение по дням; один предмет не чаще
 * раза в день; предпочтительные аудитории/время; приоритет подгрупп (английский) — ставятся первыми.
 * Мягкая цель, которую пришлось нарушить, попадает в errors с severity WARNING.
 *
 * <h2>Нормализация имён</h2>
 * Сопоставление имён групп/предметов/преподавателей/аудиторий нечувствительно к регистру, пробелам,
 * символам {@code / \ – —} (считаются «-») и латинским «двойникам» кириллицы. Если группа из листа
 * «Распределение» не найдена, пробуется сопоставление без среднего числового блока
 * («1ПР-1/26» → «1ПР-26»), при успехе выдаётся INFO {@link ErrorCode#GROUP_ALIAS}.
 *
 * <h2>Статус результата</h2>
 * {@link Status#SUCCESS} — всё размещено (WARNING/INFO допустимы); {@link Status#PARTIAL} — есть хотя бы одна
 * ошибка severity ERROR (часть пар не размещена), расписание всё равно возвращается;
 * {@link Status#ERROR} — вход непригоден (пустые листы), расписания нет.
 *
 * <p>Класс потокобезопасен: состояние живёт только внутри вызова {@code generate}. Детерминирован: один и тот же
 * вход всегда даёт один и тот же результат.
 */
public final class ScheduleAlgorithm {

    // =====================================================================================================
    //  ПУБЛИЧНЫЙ API — ENUM-ы
    // =====================================================================================================

    /** Итог генерации. */
    public enum Status { SUCCESS, PARTIAL, ERROR }

    /** Серьёзность сообщения для Валентины/UI. */
    public enum Severity { ERROR, WARNING, INFO }

    /** Тип строки на листе «Доступность преподавателей» (колонка «Тип ограничения»). */
    public enum AvailabilityType {
        /** «Доступен». */ AVAILABLE,
        /** «Недоступен». */ UNAVAILABLE,
        /** «Предпочтительно» (доступен + мягкий бонус). */ PREFERRED,
        /** «Нежелательно» (доступен, но используется только в крайнем случае). */ UNDESIRABLE
    }

    /** Тип объекта на листе «Индивидуальные правила» (+ COURSE для необязательного листа «Правила курсов»). */
    public enum ObjectType { GROUP, TEACHER, ROOM, SUBJECT, COURSE }

    /**
     * Коды сообщений. Фронт может группировать/красить по {@code code}. Серьёзность по умолчанию — в скобках.
     */
    public enum ErrorCode {
        /** (ERROR) Пустой обязательный лист — расписание построить нельзя. Status = ERROR. */
        INPUT_EMPTY(Severity.ERROR),
        /** (WARNING) Строка таблицы некорректна и пропущена (пустое имя, дубликат, мусор в ячейке). */
        INPUT_INVALID(Severity.WARNING),
        /** (WARNING) Группа из листа «Распределение»/«Подгруппы»/«Правила» не найдена на листе «Группы» — строки пропущены. */
        GROUP_NOT_FOUND(Severity.WARNING),
        /** (INFO) Название группы сопоставлено с другим написанием («1ПР-1/26» → «1ПР-26»). */
        GROUP_ALIAS(Severity.INFO),
        /** (WARNING) У группы нет ни одной строки в «Распределении преподавателей». */
        GROUP_NO_ASSIGNMENTS(Severity.WARNING),
        /** (WARNING) Предмета нет на листе «Предметы» — принят тип «Обычная». */
        SUBJECT_UNKNOWN(Severity.WARNING),
        /** (WARNING) Преподавателя нет на листе «Преподаватели» (напр. «Куратор») — ограничений доступности нет. */
        TEACHER_UNKNOWN(Severity.WARNING),
        /** (WARNING) В строке «Распределения» не указан преподаватель — урок ставится без преподавателя (см. {@link Options#scheduleWithoutTeacher()}). */
        TEACHER_NOT_ASSIGNED(Severity.WARNING),
        /** (INFO) Строка доступности без дня и/или времени трактуется как «любой день / любое время». */
        AVAILABILITY_WILDCARD(Severity.INFO),
        /** (WARNING) Для (курс, предмет) из «Распределения» нет часов на листе «Учебная нагрузка» — строка пропущена. */
        LOAD_NOT_FOUND(Severity.WARNING),
        /** (WARNING) Группы объединённого урока имеют разную нагрузку — взято максимальное значение. */
        HOURS_MISMATCH(Severity.WARNING),
        /** (WARNING) В одном уроке два раза указан один преподаватель — подгруппы объединены в один урок. */
        TEACHER_DUPLICATE_IN_LESSON(Severity.WARNING),
        /** (INFO) Размер подгруппы не найден на листе «Подгруппы» — оценён как размер группы / число подгрупп. */
        SUBGROUP_SIZE_ESTIMATED(Severity.INFO),
        /** (WARNING) Неизвестный код правила / неверное значение / объект правила не найден. */
        RULE_INVALID(Severity.WARNING),
        /** (ERROR) Нет ни одной аудитории нужного типа — предмет не может быть размещён. */
        ROOM_TYPE_MISSING(Severity.ERROR),
        /** (ERROR) Преподавателю нужно больше пар в неделю, чем у него доступных слотов («не хватает часов»). */
        TEACHER_OVERLOAD(Severity.ERROR),
        /** (ERROR) Недельная нагрузка группы больше, чем помещается в неделю. */
        GROUP_OVERLOAD(Severity.ERROR),
        /** (ERROR) Часть пар урока не удалось разместить (в сообщении — основные причины). */
        LESSON_UNPLACED(Severity.ERROR),
        /** (INFO) Остаток нагрузки меньше одной пары (напр. 1 ак.ч) — не размещён. */
        ODD_HOURS_REMAINDER(Severity.INFO),
        /** (WARNING) Урок поставлен в аудиторию, вместимость которой меньше числа студентов. */
        CAPACITY_EXCEEDED(Severity.WARNING),
        /** (WARNING) У группы остались «окна» между парами. */
        WINDOW_GROUP(Severity.WARNING),
        /** (WARNING) У преподавателя остались «окна» между парами. */
        WINDOW_TEACHER(Severity.WARNING),
        /** (WARNING) Пришлось нарушить нестрогое правило / предпочтение. */
        SOFT_RULE_VIOLATED(Severity.WARNING),
        /** (ERROR) Сработал лимит времени {@link Options#timeLimitMillis()}; результат неполный. */
        TIME_LIMIT(Severity.ERROR),
        /** (ERROR) Непредвиденное исключение внутри алгоритма. Status = ERROR. */
        INTERNAL_ERROR(Severity.ERROR);

        private final Severity defaultSeverity;
        ErrorCode(Severity s) { this.defaultSeverity = s; }
        public Severity defaultSeverity() { return defaultSeverity; }
    }

    // =====================================================================================================
    //  ПУБЛИЧНЫЙ API — ВХОД (по одному record на лист Excel; {@code row} — номер строки в Excel, 1-based, 0 = неизвестно)
    // =====================================================================================================

    /** Лист «Время пар». */
    public record TimeSlot(int number, LocalTime start, LocalTime end) {}

    /** Лист «Группы». {@code course} ≤ 0 → берётся первая цифра названия. */
    public record Group(String name, int course, String direction, int size, int row) {}

    /** Лист «Подгруппы». */
    public record Subgroup(String group, String subject, String name, int size, int row) {}

    /** Лист «Предметы». {@code roomType}: «Обычная», «Компьютерная», «Спортзал», «Лаборатория», «Актовый зал». */
    public record Subject(String name, String roomType, int row) {}

    /** Лист «Аудитории». */
    public record Room(String name, int capacity, String type, int row) {}

    /** Лист «Учебная нагрузка»: академические часы в неделю по курсу и предмету. */
    public record Workload(int course, String subject, int hoursPerWeek, int row) {}

    /** Лист «Распределение преподавателей». {@code subgroup}, {@code teacher}, {@code mergeLabel} могут быть null/пустыми. */
    public record Assignment(String group, String subject, String subgroup, String teacher, String mergeLabel, int row) {}

    /**
     * Лист «Доступность преподавателей». {@code day}: 1=Пн … 6=Сб, null = любой день; {@code start}/{@code end}: null = весь день.
     * Слот входит в интервал, если целиком лежит в [start, end].
     */
    public record Availability(String teacher, Integer day, LocalTime start, LocalTime end, AvailabilityType type, int row) {}

    /**
     * Лист «Индивидуальные правила» (и необязательный «Правила курсов», где {@code objectType = COURSE},
     * {@code object} = номер курса, 0 = все курсы). Коды: allowed_slots, forbidden_slots, max_lessons_per_day,
     * same_subject_once_per_day, no_gaps, allowed_days, forbidden_days, preferred_room, required_room,
     * forbidden_room, max_hours_per_week. Значения — строки как в Excel («1,2,3», «4», «Да»).
     */
    public record Rule(ObjectType objectType, String object, String code, String value, boolean strict, int row) {}

    /** Весь вход алгоритма. Любой список может быть null — станет пустым. */
    public record ScheduleInput(
            List<TimeSlot> timeSlots,
            List<Group> groups,
            List<Subgroup> subgroups,
            List<Subject> subjects,
            List<String> teachers,
            List<Room> rooms,
            List<Workload> workloads,
            List<Assignment> assignments,
            List<Availability> availability,
            List<Rule> rules) {

        public ScheduleInput {
            timeSlots = copy(timeSlots);
            groups = copy(groups);
            subgroups = copy(subgroups);
            subjects = copy(subjects);
            teachers = copy(teachers);
            rooms = copy(rooms);
            workloads = copy(workloads);
            assignments = copy(assignments);
            availability = copy(availability);
            rules = copy(rules);
        }

        private static <T> List<T> copy(List<T> l) {
            if (l == null) return List.of();
            List<T> r = new ArrayList<>(l.size());
            for (T t : l) if (t != null) r.add(t);
            return Collections.unmodifiableList(r);
        }
    }

    /**
     * Настройки генерации (не входят в Excel).
     *
     * @param weeks                  число учебных недель семестра (по умолчанию 16)
     * @param startDate              любая дата первой недели; null → поле {@code date} у уроков будет null
     * @param workingDays            учебные дни, 1=Пн…6=Сб (по умолчанию 1..5)
     * @param academicHoursPerPair   сколько академических часов в одной паре (по умолчанию 2)
     * @param timeLimitMillis        мягкий лимит времени работы (по умолчанию 45 000 мс, POST живёт максимум минуту)
     * @param scheduleWithoutTeacher ставить ли уроки, у которых в «Распределении» не указан преподаватель (по умолчанию true)
     */
    public record Options(int weeks, LocalDate startDate, Set<Integer> workingDays, int academicHoursPerPair,
                          long timeLimitMillis, boolean scheduleWithoutTeacher) {
    
        public Options {
            if (weeks <= 0) weeks = 16;
            if (academicHoursPerPair <= 0) academicHoursPerPair = 2;
            if (timeLimitMillis <= 0) timeLimitMillis = 45_000;
            if (workingDays == null || workingDays.isEmpty()) workingDays = Set.of(1, 2, 3, 4, 5);
            workingDays = Collections.unmodifiableSet(new TreeSet<>(workingDays));
        }

        public static Options defaults() { return new Options(16, null, null, 2, 45_000, true); }

        public Options withWeeks(int w) { return new Options(w, startDate, workingDays, academicHoursPerPair, timeLimitMillis, scheduleWithoutTeacher); }

        public Options withStartDate(LocalDate d) { return new Options(weeks, d, workingDays, academicHoursPerPair, timeLimitMillis, scheduleWithoutTeacher); }

        public Options withTimeLimitMillis(long ms) { return new Options(weeks, startDate, workingDays, academicHoursPerPair, ms, scheduleWithoutTeacher); }
    }

    // =====================================================================================================
    //  ПУБЛИЧНЫЙ API — ВЫХОД (именно эти поля уходят во фронт; имена согласовать с Контрактом v2)
    // =====================================================================================================

    /**
     * Один урок (одна «сессия»: преподаватель + аудитория + набор групп). Если предмет делится на подгруппы,
     * на одну пару приходится несколько Lesson с одинаковыми week/day/slot, но разными subgroup/teacher/room.
     *
     * @param id       сквозной номер «L00001»…
     * @param week     номер недели, с 1
     * @param date     ISO-дата (yyyy-MM-dd) или null, если не задан {@link Options#startDate()}
     * @param day      1=Пн…6=Сб
     * @param dayName  «Понедельник»…
     * @param slot     номер пары из листа «Время пар»
     * @param start    «HH:mm»
     * @param end      «HH:mm»
     * @param groups   группы, присутствующие на уроке (для объединённых уроков — несколько). Фильтр по группе = {@code groups.contains(x)}
     * @param subgroup подгруппа или null
     * @param teacher  ФИО или null (если не назначен)
     * @param room     аудитория
     * @param students число студентов на уроке
     */
    public record Lesson(String id, int week, String date, int day, String dayName, int slot, String start, String end,
                         List<String> groups, String subgroup, String subject, String teacher, String room, int students) {}

    /**
     * Сообщение об ошибке / предупреждении. Поля-«указатели» (teacher/group/subject/room/week/day/slot/sheet/row)
     * заполняются, когда они известны, иначе null — для подсветки в UI.
     */
    public record ScheduleError(Severity severity, ErrorCode code, String message,
                                String teacher, String group, String subject, String room,
                                Integer week, Integer day, Integer slot, String sheet, Integer row) {

        public static ScheduleError of(ErrorCode code, String message) {
            return new ScheduleError(code.defaultSeverity(), code, message, null, null, null, null, null, null, null, null, null);
        }
    }

    /** Результат. {@code errors} отсортированы: ERROR → WARNING → INFO. {@code schedule} — по неделе, дню, паре. */
    public record ScheduleResult(Status status, List<ScheduleError> errors, List<Lesson> schedule) {}

    // =====================================================================================================
    //  ПУБЛИЧНЫЙ МЕТОД
    // =====================================================================================================

    public ScheduleAlgorithm() {}

    /** {@link #generate(ScheduleInput, Options)} с настройками по умолчанию. */
    public ScheduleResult generate(ScheduleInput input) {
        return generate(input, Options.defaults());
    }

    /**
     * Составляет расписание.
     *
     * @param input   разобранный Excel (не null)
     * @param options настройки; null → {@link Options#defaults()}
     * @return результат; никогда не null; исключений наружу не бросает (кроме NPE на null input)
     */
    public ScheduleResult generate(ScheduleInput input, Options options) {
        Objects.requireNonNull(input, "input");
        Options opt = options == null ? Options.defaults() : options;
        try {
            return new Engine(input, opt).run();
        } catch (RuntimeException ex) {
            return new ScheduleResult(Status.ERROR,
                    List.of(ScheduleError.of(ErrorCode.INTERNAL_ERROR, "Внутренняя ошибка алгоритма: " + ex)),
                    List.of());
        }
    }

    // =====================================================================================================
    //  РЕАЛИЗАЦИЯ (ниже — приватная кухня, тестам она не нужна)
    // =====================================================================================================

    private static final String S_SLOTS = "Время пар", S_GROUPS = "Группы", S_SUBGROUPS = "Подгруппы",
            S_SUBJECTS = "Предметы", S_ROOMS = "Аудитории", S_LOAD = "Учебная нагрузка",
            S_ASSIGN = "Распределение преподавателей", S_AVAIL = "Доступность преподавателей",
            S_RULES = "Индивидуальные правила", S_COURSE_RULES = "Правила курсов";
    private static final String[] DAY_NAMES = {"Понедельник", "Вторник", "Среда", "Четверг", "Пятница", "Суббота"};
    private static final int MAX_DAYS = 6;
    private static final int MAX_SLOTS = 30;
    private static final DateTimeFormatter HHMM = DateTimeFormatter.ofPattern("HH:mm");

    /** Нормализация ключа: без пробелов, верхний регистр, «/\–—» → «-», латинские двойники → кириллица. */
    public static String norm(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (char ch : s.toCharArray()) {
            if (Character.isWhitespace(ch) || ch == ' ') continue;
            sb.append(fold(ch));
        }
        return sb.toString();
    }

    private static char fold(char c) {
        c = Character.toUpperCase(c);
        switch (c) {
            case '/': case '\\': case '–': case '—': case '‑': case '−': return '-';
            case 'Ё': return 'Е';                       // Ё → Е
            case 'A': return 'А'; case 'B': return 'В'; case 'C': return 'С';
            case 'E': return 'Е'; case 'H': return 'Н'; case 'K': return 'К';
            case 'M': return 'М'; case 'O': return 'О'; case 'P': return 'Р';
            case 'T': return 'Т'; case 'X': return 'Х'; case 'Y': return 'У';
            default: return c;
        }
    }

    private static boolean bit(int mask, int s) { return (mask & (1 << s)) != 0; }

    private static boolean contiguous(int mask) {
        if (mask == 0) return true;
        int m = mask >>> Integer.numberOfTrailingZeros(mask);
        return (m & (m + 1)) == 0;
    }

    private static int gapCount(int mask) {
        if (mask == 0) return 0;
        int lo = Integer.numberOfTrailingZeros(mask);
        int hi = 31 - Integer.numberOfLeadingZeros(mask);
        return hi - lo + 1 - Integer.bitCount(mask);
    }

    private static int gapsAdded(int mask, int s) { return gapCount(mask | (1 << s)) - gapCount(mask); }

    private static Integer parseIntLoose(String v) {
        if (v == null) return null;
        String t = v.trim().replace(',', '.');
        if (t.isEmpty()) return null;
        try {
            double dv = Double.parseDouble(t);
            if (dv != Math.rint(dv)) return null;
            return (int) dv;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Set<Integer> parseInts(String v) {
        if (v == null || v.isBlank()) return null;
        Set<Integer> r = new TreeSet<>();
        for (String p : v.split("[,;\\s]+")) {
            if (p.isBlank()) continue;
            Integer n = parseIntLoose(p);
            if (n == null) return null;
            r.add(n);
        }
        return r.isEmpty() ? null : r;
    }

    private static Boolean parseBool(String v) {
        if (v == null) return null;
        switch (v.trim().toLowerCase(Locale.ROOT)) {
            case "да": case "yes": case "true": case "1": case "y": case "+": case "истина": return Boolean.TRUE;
            case "нет": case "no": case "false": case "0": case "n": case "-": case "ложь": return Boolean.FALSE;
            default: return null;
        }
    }

    // ---------- внутренние структуры ----------

    private record Flagged<T>(T v, boolean strict) {}

    private record Soft(String code, String kind, String name) {}

    private enum Reason {
        GROUP_BUSY("у группы в эти слоты уже есть другие пары"),
        GROUP_LIMIT("лимиты группы (пар в день / предмет раз в день / правила дней и пар)"),
        GAP("иначе образовалось бы «окно»"),
        TEACHER_BUSY("преподаватель занят другим уроком"),
        TEACHER_UNAVAILABLE("преподаватель недоступен в это время"),
        TEACHER_LIMIT("лимиты преподавателя (пар в день / часов в неделю / правила)"),
        ROOM_NONE("нет свободной подходящей аудитории");
        final String text;
        Reason(String t) { text = t; }
    }

    /** Ограничения объекта (группы, преподавателя, аудитории, предмета) из правил. */
    private static final class Cons {
        Flagged<Set<Integer>> allowedSlots, forbiddenSlots, allowedDays, forbiddenDays;
        Flagged<Integer> maxPerDay, maxHours;
        Flagged<Boolean> noGaps, sameSubjectOnce;
        Flagged<String> preferredRoom, requiredRoom;
        final Set<String> forbiddenRooms = new HashSet<>();

        /** Копия {@code this}, поверх которой наложено всё, что задано в {@code over}. */
        Cons overlaid(Cons over) {
            Cons r = new Cons();
            r.allowedSlots = over.allowedSlots != null ? over.allowedSlots : allowedSlots;
            r.forbiddenSlots = over.forbiddenSlots != null ? over.forbiddenSlots : forbiddenSlots;
            r.allowedDays = over.allowedDays != null ? over.allowedDays : allowedDays;
            r.forbiddenDays = over.forbiddenDays != null ? over.forbiddenDays : forbiddenDays;
            r.maxPerDay = over.maxPerDay != null ? over.maxPerDay : maxPerDay;
            r.maxHours = over.maxHours != null ? over.maxHours : maxHours;
            r.noGaps = over.noGaps != null ? over.noGaps : noGaps;
            r.sameSubjectOnce = over.sameSubjectOnce != null ? over.sameSubjectOnce : sameSubjectOnce;
            r.preferredRoom = over.preferredRoom != null ? over.preferredRoom : preferredRoom;
            r.requiredRoom = over.requiredRoom != null ? over.requiredRoom : requiredRoom;
            r.forbiddenRooms.addAll(forbiddenRooms);
            r.forbiddenRooms.addAll(over.forbiddenRooms);
            return r;
        }
    }

    private static final class GroupRt {
        int idx, course, size;
        String name, key;
        Cons cons = new Cons();
        final List<Event> events = new ArrayList<>();
    }

    private static final class TeacherRt {
        int idx;
        String name, key;
        boolean known;
        Cons cons = new Cons();
        boolean[][] avail;   // [день][слот]
        byte[][] pref;       // +1 предпочтительно, -1 нежелательно
        double weeklyPairs;
        int cells;
    }

    private static final class RoomRt {
        int idx, capacity;
        String name, key, typeKey;
        Cons cons = new Cons();
    }

    /** Один преподаватель + аудитория в рамках урока. */
    private static final class Session {
        String subgroup;
        TeacherRt teacher;
        final Map<String, Integer> sizeByPart = new LinkedHashMap<>();
        final LinkedHashSet<GroupRt> groups = new LinkedHashSet<>();
        int students, row;
    }

    /** Повторяющийся (еженедельный) урок: набор групп + параллельные сессии. */
    private static final class Event {
        int id, subjIdx, hours, remaining, due, placedWeek, firstRow;
        String subject, subjKey, roomTypeKey;
        final List<Session> sessions = new ArrayList<>();
        final List<GroupRt> groups = new ArrayList<>();
        boolean skip, priority;
        double ratio;
        int[] dayPos;      // позиция дня среди дней, где доступны все преподаватели урока (−1 — день не подходит)
        int nDaysE;
        final EnumMap<Reason, Integer> fails = new EnumMap<>(Reason.class);

        int need() { return due - placedWeek; }
    }

    private static final class Placement {
        final Event e;
        final int d, s;
        RoomRt[] rooms;
        boolean[] overflow;
        Reason fail;
        final List<Soft> softs = new ArrayList<>();
        Placement(Event e, int d, int s) { this.e = e; this.d = d; this.s = s; }
    }

    private static final class Part {
        GroupRt g;
        String subject, subjKey, subgroup, subgroupKey, label;
        TeacherRt teacher;
        int size, row, node;
    }

    private static final class Agg {
        ErrorCode code;
        String text, teacher, group, subject, room, sheet;
        Integer week, day, slot, row;
        int count;
    }

    // ---------- движок ----------

    private static final class Engine {
        final ScheduleInput in;
        final Options opt;
        final int ah;                       // академических часов в паре
        final long deadline;

        final List<ScheduleError> errors = new ArrayList<>();
        final Map<String, Agg> aggs = new LinkedHashMap<>();
        final List<Lesson> lessons = new ArrayList<>();
        final Set<String> once = new HashSet<>();

        TimeSlot[] slots;
        int nSlots;
        int[] days;

        final List<GroupRt> groups = new ArrayList<>();
        final Map<String, GroupRt> groupByKey = new HashMap<>();
        final Map<String, GroupRt> aliasCache = new HashMap<>();
        final List<TeacherRt> teachers = new ArrayList<>();
        final Map<String, TeacherRt> teacherByKey = new HashMap<>();
        final List<RoomRt> rooms = new ArrayList<>();
        final Map<String, RoomRt> roomByKey = new HashMap<>();
        final Map<String, List<RoomRt>> roomsByType = new HashMap<>();
        final Map<String, String> subjectType = new HashMap<>();      // key -> typeKey
        final Map<String, Cons> subjCons = new HashMap<>();
        final Map<String, Integer> subjIndex = new HashMap<>();
        final Map<String, Integer> sgSize = new HashMap<>();
        final List<Event> events = new ArrayList<>();

        // состояние текущей недели
        int[][] gMask, tMask, rMask;
        int[][][] subjDay;
        int[] weekHours;
        int[] dayTarget;
        boolean timedOut;

        Engine(ScheduleInput in, Options opt) {
            this.in = in;
            this.opt = opt;
            this.ah = opt.academicHoursPerPair();
            this.deadline = System.nanoTime() + opt.timeLimitMillis() * 1_000_000L;
        }

        // ------------------------------------------------------------------ сообщения

        void add(ErrorCode code, String msg, String teacher, String group, String subject, String room,
                 Integer week, Integer day, Integer slot, String sheet, int row) {
            errors.add(new ScheduleError(code.defaultSeverity(), code, msg, teacher, group, subject, room,
                    week, day, slot, sheet, row > 0 ? row : null));
        }

        void warn(ErrorCode code, String msg, String sheet, int row) {
            add(code, msg, null, null, null, null, null, null, null, sheet, row);
        }

        /** Сообщение один раз на ключ. */
        boolean first(String key) { return once.add(key); }

        void agg(String key, ErrorCode code, String text, String teacher, String group, String subject, String room,
                 Integer week, Integer day, Integer slot) {
            Agg a = aggs.get(key);
            if (a == null) {
                a = new Agg();
                a.code = code; a.text = text; a.teacher = teacher; a.group = group; a.subject = subject; a.room = room;
                a.week = week; a.day = day; a.slot = slot;
                aggs.put(key, a);
            }
            a.count++;
        }

        boolean timeUp() {
            if (!timedOut && System.nanoTime() > deadline) timedOut = true;
            return timedOut;
        }

        // ------------------------------------------------------------------ запуск

        ScheduleResult run() {
            if (!validateInput()) return new ScheduleResult(Status.ERROR, sortedErrors(), List.of());
            buildSlots();
            buildGroups();
            buildRooms();
            buildSubjects();
            buildTeachers();
            buildSubgroupSizes();
            applyRules();
            buildAvailability();
            buildEvents();
            precheck();
            schedule();
            finish();
            Status st = errors.stream().anyMatch(e -> e.severity() == Severity.ERROR) ? Status.PARTIAL : Status.SUCCESS;
            return new ScheduleResult(st, sortedErrors(), finalLessons());
        }

        boolean validateInput() {
            boolean ok = true;
            Object[][] req = {
                    {in.timeSlots().isEmpty(), S_SLOTS}, {in.groups().isEmpty(), S_GROUPS},
                    {in.rooms().isEmpty(), S_ROOMS}, {in.workloads().isEmpty(), S_LOAD},
                    {in.assignments().isEmpty(), S_ASSIGN}};
            for (Object[] r : req) {
                if ((Boolean) r[0]) {
                    ok = false;
                    warn(ErrorCode.INPUT_EMPTY, "Лист «" + r[1] + "» пуст или не найден — расписание построить нельзя.", (String) r[1], 0);
                }
            }
            return ok;
        }

        List<ScheduleError> sortedErrors() {
            List<ScheduleError> r = new ArrayList<>(errors);
            r.sort(Comparator.comparingInt(e -> e.severity().ordinal()));
            return r;
        }

        // ------------------------------------------------------------------ справочники

        void buildSlots() {
            List<TimeSlot> list = new ArrayList<>(in.timeSlots());
            list.sort(Comparator.comparingInt(TimeSlot::number));
            List<TimeSlot> ok = new ArrayList<>();
            Set<Integer> seen = new HashSet<>();
            for (TimeSlot t : list) {
                if (t.start() == null || t.end() == null || !seen.add(t.number())) {
                    warn(ErrorCode.INPUT_INVALID, "Некорректная или повторяющаяся пара №" + t.number() + " — пропущена.", S_SLOTS, 0);
                    continue;
                }
                ok.add(t);
            }
            if (ok.size() > MAX_SLOTS) {
                warn(ErrorCode.INPUT_INVALID, "Пар больше " + MAX_SLOTS + " — лишние отброшены.", S_SLOTS, 0);
                ok = ok.subList(0, MAX_SLOTS);
            }
            slots = ok.toArray(new TimeSlot[0]);
            nSlots = slots.length;
            days = opt.workingDays().stream().filter(x -> x >= 1 && x <= MAX_DAYS).mapToInt(x -> x - 1).sorted().toArray();
            if (days.length == 0) days = new int[]{0, 1, 2, 3, 4};
        }

        void buildGroups() {
            for (Group g : in.groups()) {
                String key = norm(g.name());
                if (key.isEmpty()) { warn(ErrorCode.INPUT_INVALID, "Пустое название группы — строка пропущена.", S_GROUPS, g.row()); continue; }
                if (groupByKey.containsKey(key)) { warn(ErrorCode.INPUT_INVALID, "Группа «" + g.name() + "» указана повторно — дубль пропущен.", S_GROUPS, g.row()); continue; }
                GroupRt r = new GroupRt();
                r.idx = groups.size();
                r.name = g.name().trim();
                r.key = key;
                r.size = Math.max(0, g.size());
                int c = g.course();
                if (c <= 0 && Character.isDigit(key.charAt(0))) c = key.charAt(0) - '0';
                r.course = c;
                groups.add(r);
                groupByKey.put(key, r);
            }
        }

        private static String strip(String k) {
            String[] p = k.split("-");
            if (p.length == 3 && p[1].matches("\\d+")) return p[0] + "-" + p[2];
            return k;
        }

        GroupRt findGroup(String raw, String sheet, int row) {
            String k = norm(raw);
            if (k.isEmpty()) return null;
            GroupRt g = groupByKey.get(k);
            if (g != null) return g;
            if (aliasCache.containsKey(k)) return aliasCache.get(k);
            String st = strip(k);
            GroupRt found = null;
            int cnt = 0;
            for (GroupRt c : groups) if (strip(c.key).equals(st)) { found = c; cnt++; }
            if (cnt == 1) {
                aliasCache.put(k, found);
                warn(ErrorCode.GROUP_ALIAS, "Группа «" + raw.trim() + "» (лист «" + sheet + "») сопоставлена с «" + found.name + "».", sheet, row);
                return found;
            }
            aliasCache.put(k, null);
            if (first("gnf|" + k)) {
                add(ErrorCode.GROUP_NOT_FOUND, "Группа «" + raw.trim() + "» из листа «" + sheet + "» не найдена на листе «" + S_GROUPS + "» — связанные строки пропущены.",
                        null, raw.trim(), null, null, null, null, null, sheet, row);
            }
            return null;
        }

        void buildRooms() {
            for (Room r : in.rooms()) {
                String key = norm(r.name());
                if (key.isEmpty() || roomByKey.containsKey(key)) {
                    warn(ErrorCode.INPUT_INVALID, "Пустая или повторяющаяся аудитория — строка пропущена.", S_ROOMS, r.row());
                    continue;
                }
                RoomRt rt = new RoomRt();
                rt.idx = rooms.size();
                rt.name = r.name().trim();
                rt.key = key;
                rt.capacity = r.capacity();
                rt.typeKey = norm(r.type());
                rooms.add(rt);
                roomByKey.put(key, rt);
                roomsByType.computeIfAbsent(rt.typeKey, x -> new ArrayList<>()).add(rt);
            }
        }

        void buildSubjects() {
            for (Subject s : in.subjects()) {
                String key = norm(s.name());
                if (key.isEmpty()) continue;
                subjectType.putIfAbsent(key, norm(s.roomType()).isEmpty() ? norm("Обычная") : norm(s.roomType()));
            }
        }

        int subjIdx(String key) {
            return subjIndex.computeIfAbsent(key, k -> subjIndex.size());
        }

        void buildTeachers() {
            for (String name : in.teachers()) {
                String key = norm(name);
                if (key.isEmpty() || teacherByKey.containsKey(key)) continue;
                newTeacher(name.trim(), key, true);
            }
        }

        TeacherRt newTeacher(String name, String key, boolean known) {
            TeacherRt t = new TeacherRt();
            t.idx = teachers.size();
            t.name = name;
            t.key = key;
            t.known = known;
            t.avail = new boolean[MAX_DAYS][nSlots];
            t.pref = new byte[MAX_DAYS][nSlots];
            for (boolean[] row : t.avail) Arrays.fill(row, true);
            teachers.add(t);
            teacherByKey.put(key, t);
            return t;
        }

        void buildSubgroupSizes() {
            for (Subgroup sg : in.subgroups()) {
                GroupRt g = findGroup(sg.group(), S_SUBGROUPS, sg.row());
                if (g == null) continue;
                sgSize.put(g.idx + "|" + norm(sg.subject()) + "|" + norm(sg.name()), sg.size());
            }
        }

        // ------------------------------------------------------------------ правила

        void applyRules() {
            Map<Integer, List<Rule>> courseRules = new HashMap<>();
            for (Rule r : in.rules()) {
                String sheet = r.objectType() == ObjectType.COURSE ? S_COURSE_RULES : S_RULES;
                if (r.objectType() == null || r.code() == null || r.code().isBlank()) {
                    warn(ErrorCode.RULE_INVALID, "Правило без типа объекта или кода — пропущено.", sheet, r.row());
                    continue;
                }
                String obj = r.object() == null ? "" : r.object().trim();
                switch (r.objectType()) {
                    case COURSE -> {
                        Integer n = parseIntLoose(obj);
                        if (n == null) warn(ErrorCode.RULE_INVALID, "Номер курса «" + obj + "» в правиле не распознан.", sheet, r.row());
                        else courseRules.computeIfAbsent(n, x -> new ArrayList<>()).add(r);
                    }
                    case GROUP -> {
                        GroupRt g = findGroup(obj, sheet, r.row());
                        if (g != null) applyRule(g.cons, r, sheet);
                    }
                    case TEACHER -> {
                        TeacherRt t = teacherByKey.get(norm(obj));
                        if (t == null) warn(ErrorCode.RULE_INVALID, "Преподаватель «" + obj + "» из правила не найден на листе «Преподаватели».", sheet, r.row());
                        else applyRule(t.cons, r, sheet);
                    }
                    case ROOM -> {
                        RoomRt rm = roomByKey.get(norm(obj));
                        if (rm == null) warn(ErrorCode.RULE_INVALID, "Аудитория «" + obj + "» из правила не найдена.", sheet, r.row());
                        else applyRule(rm.cons, r, sheet);
                    }
                    case SUBJECT -> {
                        String k = norm(obj);
                        if (!subjectType.containsKey(k)) warn(ErrorCode.RULE_INVALID, "Предмет «" + obj + "» из правила не найден на листе «Предметы».", sheet, r.row());
                        else applyRule(subjCons.computeIfAbsent(k, x -> new Cons()), r, sheet);
                    }
                }
            }
            // правила курсов: для курса — своё правило по коду, иначе правило курса 0; индивидуальные правила группы сильнее
            for (GroupRt g : groups) {
                List<Rule> own = courseRules.getOrDefault(g.course, List.of());
                List<Rule> all = courseRules.getOrDefault(0, List.of());
                Set<String> ownCodes = new HashSet<>();
                for (Rule r : own) ownCodes.add(r.code().trim().toLowerCase(Locale.ROOT));
                Cons base = new Cons();
                for (Rule r : all) if (!ownCodes.contains(r.code().trim().toLowerCase(Locale.ROOT))) applyRule(base, r, S_COURSE_RULES);
                for (Rule r : own) applyRule(base, r, S_COURSE_RULES);
                g.cons = base.overlaid(g.cons);
            }
        }

        void applyRule(Cons c, Rule r, String sheet) {
            String code = r.code().trim().toLowerCase(Locale.ROOT);
            String v = r.value() == null ? "" : r.value().trim();
            boolean st = r.strict();
            boolean bad = false;
            switch (code) {
                case "allowed_slots" -> { Set<Integer> s = parseInts(v); if (s == null) bad = true; else c.allowedSlots = new Flagged<>(s, st); }
                case "forbidden_slots" -> { Set<Integer> s = parseInts(v); if (s == null) bad = true; else c.forbiddenSlots = new Flagged<>(s, st); }
                case "allowed_days" -> { Set<Integer> s = parseInts(v); if (s == null) bad = true; else c.allowedDays = new Flagged<>(s, st); }
                case "forbidden_days" -> { Set<Integer> s = parseInts(v); if (s == null) bad = true; else c.forbiddenDays = new Flagged<>(s, st); }
                case "max_lessons_per_day" -> { Integer n = parseIntLoose(v); if (n == null || n < 0) bad = true; else c.maxPerDay = new Flagged<>(n, st); }
                case "max_hours_per_week" -> { Integer n = parseIntLoose(v); if (n == null || n < 0) bad = true; else c.maxHours = new Flagged<>(n, st); }
                case "no_gaps" -> { Boolean b = parseBool(v); if (b == null) bad = true; else c.noGaps = new Flagged<>(b, st); }
                case "same_subject_once_per_day" -> { Boolean b = parseBool(v); if (b == null) bad = true; else c.sameSubjectOnce = new Flagged<>(b, st); }
                case "preferred_room", "required_room" -> {
                    String k = norm(v);
                    if (k.isEmpty() || !roomByKey.containsKey(k)) bad = true;
                    else if (code.equals("preferred_room")) c.preferredRoom = new Flagged<>(k, st);
                    else c.requiredRoom = new Flagged<>(k, st);
                }
                case "forbidden_room" -> {
                    for (String p : v.split("[,;]")) if (!norm(p).isEmpty()) c.forbiddenRooms.add(norm(p));
                    if (c.forbiddenRooms.isEmpty()) bad = true;
                }
                default -> {
                    warn(ErrorCode.RULE_INVALID, "Неизвестный код правила «" + r.code() + "» — пропущено.", sheet, r.row());
                    return;
                }
            }
            if (bad) warn(ErrorCode.RULE_INVALID, "Значение «" + v + "» не подходит для правила «" + code + "» (или аудитория не найдена) — правило пропущено.", sheet, r.row());
        }

        // ------------------------------------------------------------------ доступность преподавателей

        void buildAvailability() {
            Map<TeacherRt, List<Availability>> by = new LinkedHashMap<>();
            for (Availability a : in.availability()) {
                TeacherRt t = teacherByKey.get(norm(a.teacher()));
                if (t == null) {
                    warn(ErrorCode.INPUT_INVALID, "Преподаватель «" + a.teacher() + "» из листа доступности не найден на листе «Преподаватели» — строка пропущена.", S_AVAIL, a.row());
                    continue;
                }
                if (a.type() == null) { warn(ErrorCode.INPUT_INVALID, "Не распознан тип ограничения — строка пропущена.", S_AVAIL, a.row()); continue; }
                if (a.day() != null && (a.day() < 1 || a.day() > MAX_DAYS)) {
                    warn(ErrorCode.INPUT_INVALID, "Некорректный день недели у «" + t.name + "» — строка пропущена.", S_AVAIL, a.row());
                    continue;
                }
                by.computeIfAbsent(t, x -> new ArrayList<>()).add(a);
            }
            for (Map.Entry<TeacherRt, List<Availability>> en : by.entrySet()) {
                TeacherRt t = en.getKey();
                List<Availability> rows = en.getValue();
                boolean positive = rows.stream().anyMatch(a -> a.type() == AvailabilityType.AVAILABLE || a.type() == AvailabilityType.PREFERRED);
                if (positive) for (boolean[] r : t.avail) Arrays.fill(r, false);
                for (Availability a : rows) {
                    if (a.type() != AvailabilityType.AVAILABLE && a.type() != AvailabilityType.PREFERRED) continue;
                    if (a.day() == null || a.start() == null || a.end() == null) {
                        add(ErrorCode.AVAILABILITY_WILDCARD, "У «" + t.name + "» в строке доступности не указан день и/или время — считается «любой день / любое время».",
                                t.name, null, null, null, null, null, null, S_AVAIL, a.row());
                    }
                    apply(t, a, true);
                }
                for (Availability a : rows) {
                    if (a.type() == AvailabilityType.UNAVAILABLE || a.type() == AvailabilityType.UNDESIRABLE) apply(t, a, false);
                }
            }
            for (TeacherRt t : teachers) countCells(t);
        }

        void apply(TeacherRt t, Availability a, boolean positive) {
            for (int d = 0; d < MAX_DAYS; d++) {
                if (a.day() != null && a.day() - 1 != d) continue;
                for (int s = 0; s < nSlots; s++) {
                    boolean inside = (a.start() == null || !slots[s].start().isBefore(a.start()))
                            && (a.end() == null || !slots[s].end().isAfter(a.end()));
                    if (!inside) continue;
                    switch (a.type()) {
                        case AVAILABLE -> t.avail[d][s] = true;
                        case PREFERRED -> { t.avail[d][s] = true; t.pref[d][s] = 1; }
                        case UNAVAILABLE -> t.avail[d][s] = false;
                        case UNDESIRABLE -> t.pref[d][s] = -1;
                    }
                }
            }
        }

        void countCells(TeacherRt t) {
            int c = 0;
            for (int d : days) for (int s = 0; s < nSlots; s++) if (t.avail[d][s]) c++;
            t.cells = c;
        }

        // ------------------------------------------------------------------ уроки

        TeacherRt teacherOf(String raw, String group, String subject, int row) {
            if (raw == null || raw.isBlank()) {
                add(ErrorCode.TEACHER_NOT_ASSIGNED, "Не указан преподаватель: группа «" + group + "», предмет «" + subject + "»"
                                + (opt.scheduleWithoutTeacher() ? " — урок поставлен без преподавателя." : " — урок не поставлен."),
                        null, group, subject, null, null, null, null, S_ASSIGN, row);
                return null;
            }
            String key = norm(raw);
            TeacherRt t = teacherByKey.get(key);
            if (t == null) {
                t = newTeacher(raw.trim(), key, false);
                countCells(t);
                add(ErrorCode.TEACHER_UNKNOWN, "Преподаватель «" + raw.trim() + "» отсутствует на листе «Преподаватели» — ограничений доступности нет.",
                        raw.trim(), null, null, null, null, null, null, S_ASSIGN, row);
            }
            return t;
        }

        int[] uf;
        int find(int x) { while (uf[x] != x) { uf[x] = uf[uf[x]]; x = uf[x]; } return x; }
        void union(int a, int b) { a = find(a); b = find(b); if (a != b) uf[Math.max(a, b)] = Math.min(a, b); }

        void buildEvents() {
            Map<String, Integer> load = new HashMap<>();
            for (Workload w : in.workloads()) load.putIfAbsent(w.course() + "|" + norm(w.subject()), w.hoursPerWeek());

            List<Part> parts = new ArrayList<>();
            Map<String, Integer> nodeIds = new LinkedHashMap<>();
            Set<GroupRt> withAssign = new HashSet<>();
            for (Assignment a : in.assignments()) {
                String sk = norm(a.subject());
                if (norm(a.group()).isEmpty() || sk.isEmpty()) {
                    warn(ErrorCode.INPUT_INVALID, "В строке не указана группа или предмет — строка пропущена.", S_ASSIGN, a.row());
                    continue;
                }
                GroupRt g = findGroup(a.group(), S_ASSIGN, a.row());
                if (g == null) continue;
                Integer hours = load.get(g.course + "|" + sk);
                if (hours == null) {
                    add(ErrorCode.LOAD_NOT_FOUND, "Для курса " + g.course + " и предмета «" + a.subject().trim() + "» нет часов на листе «Учебная нагрузка» — строка пропущена.",
                            null, g.name, a.subject().trim(), null, null, null, null, S_ASSIGN, a.row());
                    continue;
                }
                withAssign.add(g);
                if (hours <= 0) continue;
                if (!subjectType.containsKey(sk) && first("su|" + sk)) {
                    add(ErrorCode.SUBJECT_UNKNOWN, "Предмет «" + a.subject().trim() + "» не найден на листе «Предметы» — принят тип аудитории «Обычная».",
                            null, null, a.subject().trim(), null, null, null, null, S_ASSIGN, a.row());
                }
                Part p = new Part();
                p.g = g;
                p.subject = a.subject().trim();
                p.subjKey = sk;
                p.subgroup = a.subgroup() == null || a.subgroup().isBlank() ? null : a.subgroup().trim();
                p.subgroupKey = p.subgroup == null ? "" : norm(p.subgroup);
                p.label = norm(a.mergeLabel());
                p.row = a.row();
                p.teacher = teacherOf(a.teacher(), g.name, p.subject, a.row());
                if (p.teacher == null && !opt.scheduleWithoutTeacher()) continue;
                p.node = nodeIds.computeIfAbsent(g.idx + "|" + sk, x -> nodeIds.size());
                parts.add(p);
            }
            for (GroupRt g : groups) {
                if (!withAssign.contains(g)) {
                    add(ErrorCode.GROUP_NO_ASSIGNMENTS, "У группы «" + g.name + "» нет ни одной подходящей строки на листе «" + S_ASSIGN + "» — расписание для неё не составлено.",
                            null, g.name, null, null, null, null, null, S_ASSIGN, 0);
                }
            }

            // размеры подгрупп
            Map<String, Integer> subCount = new HashMap<>();
            for (Part p : parts) if (p.subgroup != null) subCount.merge(p.g.idx + "|" + p.subjKey, 1, Integer::sum);
            for (Part p : parts) {
                if (p.subgroup == null) { p.size = p.g.size; continue; }
                Integer sz = sgSize.get(p.g.idx + "|" + p.subjKey + "|" + p.subgroupKey);
                if (sz == null) {
                    int m = Math.max(1, subCount.getOrDefault(p.g.idx + "|" + p.subjKey, 1));
                    sz = (p.g.size + m - 1) / m;
                    add(ErrorCode.SUBGROUP_SIZE_ESTIMATED, "Размер подгруппы «" + p.subgroup + "» (" + p.g.name + ", " + p.subject + ") не найден на листе «Подгруппы» — оценён в " + sz + " чел.",
                            null, p.g.name, p.subject, null, null, null, null, S_ASSIGN, p.row);
                }
                p.size = sz;
            }

            // объединение: одинаковая метка, либо одинаковая подгруппа + преподаватель
            uf = new int[nodeIds.size()];
            for (int i = 0; i < uf.length; i++) uf[i] = i;
            Map<String, Integer> mergeFirst = new HashMap<>();
            for (Part p : parts) {
                String mk = !p.label.isEmpty() ? "L|" + p.label + "|" + p.subjKey
                        : (!p.subgroupKey.isEmpty() && p.teacher != null ? "S|" + p.subjKey + "|" + p.subgroupKey + "|" + p.teacher.key : null);
                if (mk == null) continue;
                Integer f = mergeFirst.putIfAbsent(mk, p.node);
                if (f != null) union(f, p.node);
            }
            Map<Integer, List<Part>> clusters = new LinkedHashMap<>();
            for (Part p : parts) clusters.computeIfAbsent(find(p.node), x -> new ArrayList<>()).add(p);

            for (List<Part> cl : clusters.values()) {
                Event e = new Event();
                e.id = events.size();
                Part f0 = cl.get(0);
                e.subject = f0.subject;
                e.subjKey = f0.subjKey;
                e.subjIdx = subjIdx(f0.subjKey);
                e.firstRow = f0.row;
                e.roomTypeKey = subjectType.getOrDefault(f0.subjKey, norm("Обычная"));
                Map<String, Session> sess = new LinkedHashMap<>();
                int hmin = Integer.MAX_VALUE, hmax = 0;
                LinkedHashSet<GroupRt> gs = new LinkedHashSet<>();
                for (Part p : cl) {
                    gs.add(p.g);
                    int h = load.get(p.g.course + "|" + p.subjKey);
                    hmin = Math.min(hmin, h);
                    hmax = Math.max(hmax, h);
                    String tk = p.teacher == null ? "" : p.teacher.key;
                    String sk = (!p.label.isEmpty() || !p.subgroupKey.isEmpty())
                            ? p.label + "|" + p.subgroupKey + "|" + tk
                            : "G" + p.g.idx + "|" + tk;
                    Session s = sess.computeIfAbsent(sk, x -> new Session());
                    if (s.subgroup == null) s.subgroup = p.subgroup;
                    s.teacher = p.teacher;
                    s.groups.add(p.g);
                    s.sizeByPart.put(p.g.idx + "|" + p.subgroupKey, p.size);
                    if (s.row == 0) s.row = p.row;
                }
                // один преподаватель на двух сессиях одного урока невозможен физически → объединяем
                Map<String, Session> byTeacher = new LinkedHashMap<>();
                for (Session s : sess.values()) {
                    if (s.teacher == null) { e.sessions.add(s); continue; }
                    Session ex = byTeacher.get(s.teacher.key);
                    if (ex == null) { byTeacher.put(s.teacher.key, s); e.sessions.add(s); continue; }
                    add(ErrorCode.TEACHER_DUPLICATE_IN_LESSON, "Преподаватель «" + s.teacher.name + "» указан для нескольких подгрупп одного урока «" + e.subject
                                    + "» — подгруппы объединены в один урок.", s.teacher.name, null, e.subject, null, null, null, null, S_ASSIGN, s.row);
                    ex.subgroup = ex.subgroup == null ? s.subgroup : (s.subgroup == null ? ex.subgroup : ex.subgroup + "+" + s.subgroup);
                    ex.groups.addAll(s.groups);
                    ex.sizeByPart.putAll(s.sizeByPart);
                }
                for (Session s : e.sessions) s.students = s.sizeByPart.values().stream().mapToInt(Integer::intValue).sum();
                e.groups.addAll(gs);
                e.hours = hmax;
                e.priority = e.sessions.size() > 1 || e.groups.size() > 1;
                if (hmin != hmax) {
                    add(ErrorCode.HOURS_MISMATCH, "У объединённого урока «" + e.subject + "» (группы " + names(e.groups) + ") разная нагрузка по группам — взято максимальное значение: " + hmax + " ак.ч/нед.",
                            null, names(e.groups), e.subject, null, null, null, null, S_LOAD, 0);
                }
                // тип аудитории должен существовать
                if (!roomsByType.containsKey(e.roomTypeKey) && requiredRoomOf(e, e.sessions.get(0)) == null) {
                    add(ErrorCode.ROOM_TYPE_MISSING, "Нет ни одной аудитории типа «" + typeTitle(e.roomTypeKey) + "» для предмета «" + e.subject + "» (группы " + names(e.groups) + ") — урок не размещён.",
                            null, names(e.groups), e.subject, null, null, null, null, S_ROOMS, 0);
                    e.skip = true;
                }
                events.add(e);
                if (!e.skip) for (GroupRt g : e.groups) g.events.add(e);
            }
        }

        String typeTitle(String typeKey) {
            for (Subject s : in.subjects()) if (norm(s.roomType()).equals(typeKey)) return s.roomType().trim();
            return typeKey;
        }

        static String names(Collection<GroupRt> gs) {
            StringBuilder sb = new StringBuilder();
            for (GroupRt g : gs) { if (sb.length() > 0) sb.append(", "); sb.append(g.name); }
            return sb.toString();
        }

        String requiredRoomOf(Event e, Session s) {
            for (GroupRt g : s.groups) if (g.cons.requiredRoom != null) return g.cons.requiredRoom.v();
            Cons sc = subjCons.get(e.subjKey);
            if (sc != null && sc.requiredRoom != null) return sc.requiredRoom.v();
            if (s.teacher != null && s.teacher.cons.requiredRoom != null) return s.teacher.cons.requiredRoom.v();
            return null;
        }

        String preferredRoomOf(Event e, Session s) {
            for (GroupRt g : s.groups) if (g.cons.preferredRoom != null) return g.cons.preferredRoom.v();
            Cons sc = subjCons.get(e.subjKey);
            if (sc != null && sc.preferredRoom != null) return sc.preferredRoom.v();
            if (s.teacher != null && s.teacher.cons.preferredRoom != null) return s.teacher.cons.preferredRoom.v();
            return null;
        }

        // ------------------------------------------------------------------ предварительные проверки

        boolean hardOk(Cons c, int slotNo, int dayNo) {
            if (c.allowedSlots != null && c.allowedSlots.strict() && !c.allowedSlots.v().contains(slotNo)) return false;
            if (c.forbiddenSlots != null && c.forbiddenSlots.strict() && c.forbiddenSlots.v().contains(slotNo)) return false;
            if (c.allowedDays != null && c.allowedDays.strict() && !c.allowedDays.v().contains(dayNo)) return false;
            if (c.forbiddenDays != null && c.forbiddenDays.strict() && c.forbiddenDays.v().contains(dayNo)) return false;
            return true;
        }

        void precheck() {
            for (TeacherRt t : teachers) t.weeklyPairs = 0;
            for (Event e : events) {
                if (e.skip) continue;
                for (Session s : e.sessions) if (s.teacher != null) s.teacher.weeklyPairs += e.hours / (double) ah;
            }
            for (TeacherRt t : teachers) {
                int cells = 0;
                for (int d : days) {
                    int c = 0;
                    for (int s = 0; s < nSlots; s++) if (t.avail[d][s] && hardOk(t.cons, slots[s].number(), d + 1)) c++;
                    if (t.cons.maxPerDay != null && t.cons.maxPerDay.strict()) c = Math.min(c, t.cons.maxPerDay.v());
                    cells += c;
                }
                if (t.cons.maxHours != null && t.cons.maxHours.strict()) cells = Math.min(cells, t.cons.maxHours.v() / ah);
                if (t.weeklyPairs > cells + 1e-9) {
                    add(ErrorCode.TEACHER_OVERLOAD, "Преподавателю «" + t.name + "» не хватает доступных часов: по нагрузке нужно " + fmt(t.weeklyPairs)
                                    + " пар в неделю, а по его доступности и ограничениям помещается не более " + cells + ".",
                            t.name, null, null, null, null, null, null, S_AVAIL, 0);
                }
            }
            for (GroupRt g : groups) {
                double need = 0;
                for (Event e : g.events) need += e.hours / (double) ah;
                int perDay = nSlots;
                if (g.cons.maxPerDay != null && g.cons.maxPerDay.strict()) perDay = Math.min(perDay, g.cons.maxPerDay.v());
                int cap = perDay * days.length;
                if (need > cap + 1e-9) {
                    add(ErrorCode.GROUP_OVERLOAD, "У группы «" + g.name + "» нагрузка " + fmt(need) + " пар в неделю не помещается в неделю (максимум " + cap + ").",
                            null, g.name, null, null, null, null, null, S_LOAD, 0);
                }
            }
            for (Event e : events) {
                double r = 0;
                for (Session s : e.sessions) if (s.teacher != null) r = Math.max(r, s.teacher.weeklyPairs / Math.max(1, s.teacher.cells));
                e.ratio = r;
                // дни, в которые урок вообще можно провести (у всех его преподавателей есть доступные пары)
                e.dayPos = new int[MAX_DAYS];
                Arrays.fill(e.dayPos, -1);
                int k = 0;
                for (int d : days) {
                    boolean ok = true;
                    for (Session s : e.sessions) {
                        if (s.teacher == null) continue;
                        boolean any = false;
                        for (int sl = 0; sl < nSlots && !any; sl++) any = s.teacher.avail[d][sl] && hardOk(s.teacher.cons, slots[sl].number(), d + 1);
                        if (!any) { ok = false; break; }
                    }
                    if (ok) e.dayPos[d] = k++;
                }
                e.nDaysE = k;
            }
        }

        static String fmt(double d) {
            return d == Math.rint(d) ? String.valueOf((long) d) : String.format(Locale.ROOT, "%.1f", d);
        }

        // ------------------------------------------------------------------ планирование

        void schedule() {
            int G = groups.size(), T = teachers.size(), R = rooms.size();
            gMask = new int[G][MAX_DAYS];
            tMask = new int[T][MAX_DAYS];
            rMask = new int[R][MAX_DAYS];
            weekHours = new int[T];
            subjDay = new int[G][MAX_DAYS][Math.max(1, subjIndex.size())];
            dayTarget = new int[G];

            for (int week = 1; week <= opt.weeks(); week++) {
                if (timeUp()) break;
                for (int[] r : gMask) Arrays.fill(r, 0);
                for (int[] r : tMask) Arrays.fill(r, 0);
                for (int[] r : rMask) Arrays.fill(r, 0);
                Arrays.fill(weekHours, 0);
                for (int[][] a : subjDay) for (int[] b : a) Arrays.fill(b, 0);
                for (Event e : events) {
                    if (e.skip) continue;
                    e.remaining += e.hours;
                    e.due = e.remaining / ah;
                    e.placedWeek = 0;
                }

                // уровень 0: «идеальный» проход — без окон, равномерно по дням
                for (int di = 0; di < days.length; di++) {
                    if (timeUp()) break;
                    int d = days[di];
                    int daysLeft = days.length - di;
                    int[] rem = new int[groups.size()];
                    for (GroupRt g : groups) {
                        int r = 0;
                        for (Event e : g.events) r += Math.max(0, e.need());
                        rem[g.idx] = r;
                        dayTarget[g.idx] = (r + daysLeft - 1) / daysLeft;
                    }
                    // 1) «узкие» уроки (подгруппы/английский, объединённые, преподаватели с дефицитом слотов) — первыми для ВСЕХ групп
                    List<Event> prio = new ArrayList<>();
                    for (Event e : events) if (!e.skip && isHard(e) && e.need() > 0 && quotaOk(e, d)) prio.add(e);
                    prio.sort(Engine::byDifficulty);
                    for (Event e : prio) {
                        for (int s = 0; s < nSlots; s++) {
                            Placement p = tryPlace(e, d, s, 0);
                            if (p != null) { commit(p, week); break; }
                        }
                    }
                    // 2) остальные уроки — группа за группой, слот за слотом
                    List<GroupRt> order = new ArrayList<>(groups);
                    order.sort((a, b) -> Integer.compare(rem[b.idx], rem[a.idx]));
                    for (GroupRt g : order) fillGroupDay(g, d, week);
                }

                // уровень 1: «спасение» — разрешаем окна, второй раз предмет в день, нестрогие нарушения (всё с предупреждением)
                if (!timedOut) rescue(week);

                collectWindows(week);
            }
            if (timedOut) {
                add(ErrorCode.TIME_LIMIT, "Сработал лимит времени (" + opt.timeLimitMillis() + " мс): расписание составлено не полностью.",
                        null, null, null, null, null, null, null, null, 0);
            }
        }

        boolean quotaOk(Event e, int d) {
            // равномерно «размазываем» недельные пары по тем дням, когда урок вообще возможен
            int pos = e.dayPos[d];
            if (pos < 0) return false;
            int allowed = (int) Math.ceil((pos + 1) * e.due / (double) e.nDaysE);
            return e.placedWeek < allowed;
        }

        /** Уроки, которые надо ставить первыми: подгруппы/объединённые или у преподавателя почти нет свободных слотов. */
        static boolean isHard(Event e) { return e.priority || e.ratio >= 0.5; }

        /** «Сложные» уроки раньше: больше сессий/групп, у́же доступность преподавателя, больше пар осталось. */
        static int byDifficulty(Event a, Event b) {
            if (isHard(a) != isHard(b)) return isHard(a) ? -1 : 1;
            if (a.priority != b.priority) return a.priority ? -1 : 1;
            int r = Double.compare(b.ratio, a.ratio);
            if (r != 0) return r;
            r = Integer.compare(b.need(), a.need());
            return r != 0 ? r : Integer.compare(a.id, b.id);
        }

        List<Event> candidates(GroupRt g, int d) {
            List<Event> c = new ArrayList<>();
            for (Event e : g.events) if (e.need() > 0 && quotaOk(e, d)) c.add(e);
            c.sort(Engine::byDifficulty);
            return c;
        }

        void fillGroupDay(GroupRt g, int d, int week) {
            List<Event> cands = candidates(g, d);
            if (cands.isEmpty()) return;
            for (int s = 0; s < nSlots; s++) {
                if (bit(gMask[g.idx][d], s)) continue;
                if (Integer.bitCount(gMask[g.idx][d]) >= dayTarget[g.idx]) break;
                for (Event e : cands) {
                    if (e.need() <= 0 || !quotaOk(e, d)) continue;
                    Placement p = tryPlace(e, d, s, 0);
                    if (p != null) { commit(p, week); break; }
                }
            }
        }

        void rescue(int week) {
            List<Event> pend = new ArrayList<>();
            for (Event e : events) if (!e.skip && e.need() > 0) pend.add(e);
            pend.sort((a, b) -> {
                int r = Double.compare(b.ratio, a.ratio);
                return r != 0 ? r : Integer.compare(a.id, b.id);
            });
            for (Event e : pend) {
                while (e.need() > 0) {
                    if (timeUp()) return;
                    Placement best = null;
                    double bestScore = Double.MAX_VALUE;
                    for (int d : days) {
                        for (int s = 0; s < nSlots; s++) {
                            Placement p = tryPlace(e, d, s, 1);
                            if (p == null) continue;
                            double sc = score(p);
                            if (sc < bestScore) { bestScore = sc; best = p; }
                        }
                    }
                    if (best == null) break;
                    commit(best, week);
                }
            }
        }

        double score(Placement p) {
            double sc = p.s * 0.2 + p.softs.size() * 8;
            for (GroupRt g : p.e.groups) {
                int m = gMask[g.idx][p.d];
                sc += gapsAdded(m, p.s) * 10 + Integer.bitCount(m) + (subjDay[g.idx][p.d][p.e.subjIdx] > 0 ? 6 : 0);
            }
            for (Session ss : p.e.sessions) {
                if (ss.teacher == null) continue;
                int m = tMask[ss.teacher.idx][p.d];
                sc += gapsAdded(m, p.s) * 10 + Integer.bitCount(m) * 0.5 + (ss.teacher.pref[p.d][p.s] < 0 ? 4 : 0);
            }
            return sc;
        }

        // ------------------------------------------------------------------ проверка размещения

        Placement tryPlace(Event e, int d, int s, int level) {
            Placement p = new Placement(e, d, s);
            if (!check(p, level)) {
                if (level == 1 && p.fail != null) e.fails.merge(p.fail, 1, Integer::sum);
                return null;
            }
            return p;
        }

        /** Нарушение правила: строгое/уровень 0 → отказ, уровень 1 → разрешено с пометкой. */
        boolean soften(boolean violated, boolean strict, int level, Placement p, String kind, String name, String code, Reason r) {
            if (!violated) return true;
            if (strict || level == 0) { p.fail = r; return false; }
            p.softs.add(new Soft(code, kind, name));
            return true;
        }

        boolean slotDayRules(Cons c, int slotNo, int dayNo, int level, Placement p, String kind, String name, Reason r) {
            if (c.allowedSlots != null && !soften(!c.allowedSlots.v().contains(slotNo), c.allowedSlots.strict(), level, p, kind, name, "allowed_slots", r)) return false;
            if (c.forbiddenSlots != null && !soften(c.forbiddenSlots.v().contains(slotNo), c.forbiddenSlots.strict(), level, p, kind, name, "forbidden_slots", r)) return false;
            if (c.allowedDays != null && !soften(!c.allowedDays.v().contains(dayNo), c.allowedDays.strict(), level, p, kind, name, "allowed_days", r)) return false;
            if (c.forbiddenDays != null && !soften(c.forbiddenDays.v().contains(dayNo), c.forbiddenDays.strict(), level, p, kind, name, "forbidden_days", r)) return false;
            return true;
        }

        boolean gapsMatter(Cons c) { return c.noGaps == null || Boolean.TRUE.equals(c.noGaps.v()); }

        boolean check(Placement p, int level) {
            Event e = p.e;
            int d = p.d, s = p.s, bit = 1 << s;
            int slotNo = slots[s].number(), dayNo = d + 1;

            for (GroupRt g : e.groups) {
                int m = gMask[g.idx][d];
                Cons c = g.cons;
                if ((m & bit) != 0) { p.fail = Reason.GROUP_BUSY; return false; }
                if (!slotDayRules(c, slotNo, dayNo, level, p, "группы", g.name, Reason.GROUP_LIMIT)) return false;
                int cnt = Integer.bitCount(m) + 1;
                if (c.maxPerDay != null && !soften(cnt > c.maxPerDay.v(), c.maxPerDay.strict(), level, p, "группы", g.name, "max_lessons_per_day", Reason.GROUP_LIMIT)) return false;
                if (level == 0 && cnt > dayTarget[g.idx]) { p.fail = Reason.GROUP_LIMIT; return false; }
                if (subjDay[g.idx][d][e.subjIdx] > 0) {
                    Flagged<Boolean> f = c.sameSubjectOnce;
                    boolean off = f != null && Boolean.FALSE.equals(f.v());
                    if (!off) {
                        boolean ruleOn = f != null;
                        if ((ruleOn && f.strict()) || level == 0) { p.fail = Reason.GROUP_LIMIT; return false; }
                        if (ruleOn) p.softs.add(new Soft("same_subject_once_per_day", "группы", g.name));
                    }
                }
                if (level == 0 && gapsMatter(c) && !contiguous(m | bit)) { p.fail = Reason.GAP; return false; }
            }

            for (Session ss : e.sessions) {
                TeacherRt t = ss.teacher;
                if (t == null) continue;
                int m = tMask[t.idx][d];
                Cons c = t.cons;
                if ((m & bit) != 0) { p.fail = Reason.TEACHER_BUSY; return false; }
                if (!t.avail[d][s]) { p.fail = Reason.TEACHER_UNAVAILABLE; return false; }
                if (t.pref[d][s] < 0) {
                    if (level == 0) { p.fail = Reason.TEACHER_UNAVAILABLE; return false; }
                    p.softs.add(new Soft("Нежелательное время", "преподавателя", t.name));
                }
                if (!slotDayRules(c, slotNo, dayNo, level, p, "преподавателя", t.name, Reason.TEACHER_LIMIT)) return false;
                int cnt = Integer.bitCount(m) + 1;
                if (c.maxPerDay != null && !soften(cnt > c.maxPerDay.v(), c.maxPerDay.strict(), level, p, "преподавателя", t.name, "max_lessons_per_day", Reason.TEACHER_LIMIT)) return false;
                if (c.maxHours != null && !soften(weekHours[t.idx] + ah > c.maxHours.v(), c.maxHours.strict(), level, p, "преподавателя", t.name, "max_hours_per_week", Reason.TEACHER_LIMIT)) return false;
                if (level == 0 && gapsMatter(c) && !contiguous(m | bit)) { p.fail = Reason.GAP; return false; }
            }

            return assignRooms(p, level);
        }

        boolean roomFree(RoomRt r, Placement p, Event e, Session ss, boolean[] taken) {
            int d = p.d, s = p.s;
            if (taken[r.idx] || (rMask[r.idx][d] & (1 << s)) != 0) return false;
            if (r.cons.forbiddenRooms.contains(r.key)) return false;
            if (!hardOk(r.cons, slots[s].number(), d + 1)) return false;
            if (r.cons.allowedSlots != null && !r.cons.allowedSlots.v().contains(slots[s].number())) return false;
            if (r.cons.forbiddenSlots != null && r.cons.forbiddenSlots.v().contains(slots[s].number())) return false;
            if (r.cons.allowedDays != null && !r.cons.allowedDays.v().contains(d + 1)) return false;
            if (r.cons.forbiddenDays != null && r.cons.forbiddenDays.v().contains(d + 1)) return false;
            if (r.cons.maxPerDay != null && Integer.bitCount(rMask[r.idx][d]) + 1 > r.cons.maxPerDay.v()) return false;
            for (GroupRt g : ss.groups) if (g.cons.forbiddenRooms.contains(r.key)) return false;
            Cons sc = subjCons.get(e.subjKey);
            if (sc != null && sc.forbiddenRooms.contains(r.key)) return false;
            if (ss.teacher != null && ss.teacher.cons.forbiddenRooms.contains(r.key)) return false;
            return true;
        }

        boolean assignRooms(Placement p, int level) {
            Event e = p.e;
            int n = e.sessions.size();
            Integer[] order = new Integer[n];
            for (int i = 0; i < n; i++) order[i] = i;
            Arrays.sort(order, (a, b) -> Integer.compare(e.sessions.get(b).students, e.sessions.get(a).students));
            p.rooms = new RoomRt[n];
            p.overflow = new boolean[n];
            boolean[] taken = new boolean[rooms.size()];
            List<RoomRt> ofType = roomsByType.getOrDefault(e.roomTypeKey, List.of());
            for (int i : order) {
                Session ss = e.sessions.get(i);
                String req = requiredRoomOf(e, ss);
                String pref = preferredRoomOf(e, ss);
                RoomRt pick = null;
                boolean over = false;
                if (req != null) {
                    RoomRt r = roomByKey.get(req);
                    if (r != null && roomFree(r, p, e, ss, taken)) { pick = r; over = r.capacity < ss.students; }
                } else {
                    if (pref != null) {   // preferred_room — всегда мягкое, и только аудитория подходящего типа
                        RoomRt r = roomByKey.get(pref);
                        if (r != null && r.typeKey.equals(e.roomTypeKey) && r.capacity >= ss.students && roomFree(r, p, e, ss, taken)) pick = r;
                    }
                    if (pick == null) {
                        for (RoomRt r : ofType) {
                            if (r.capacity < ss.students || !roomFree(r, p, e, ss, taken)) continue;
                            if (pick == null || r.capacity < pick.capacity) pick = r;
                        }
                    }
                    if (pick == null && level == 1) {
                        for (RoomRt r : ofType) {
                            if (!roomFree(r, p, e, ss, taken)) continue;
                            if (pick == null || r.capacity > pick.capacity) pick = r;
                        }
                        over = pick != null;
                    }
                }
                if (pick == null) { p.fail = Reason.ROOM_NONE; return false; }
                taken[pick.idx] = true;
                p.rooms[i] = pick;
                p.overflow[i] = over;
                if (pref != null && !pick.key.equals(pref)) p.softs.add(new Soft("preferred_room", "группы", groupsOf(ss)));
            }
            return true;
        }

        String groupsOf(Session ss) { return names(ss.groups); }

        // ------------------------------------------------------------------ фиксация

        void commit(Placement p, int week) {
            Event e = p.e;
            int d = p.d, s = p.s, bit = 1 << s;
            for (GroupRt g : e.groups) { gMask[g.idx][d] |= bit; subjDay[g.idx][d][e.subjIdx]++; }
            String date = null;
            if (opt.startDate() != null) {
                date = opt.startDate().with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).plusWeeks(week - 1L).plusDays(d).toString();
            }
            for (int i = 0; i < e.sessions.size(); i++) {
                Session ss = e.sessions.get(i);
                RoomRt r = p.rooms[i];
                rMask[r.idx][d] |= bit;
                if (ss.teacher != null) { tMask[ss.teacher.idx][d] |= bit; weekHours[ss.teacher.idx] += ah; }
                if (p.overflow[i]) {
                    agg("cap|" + e.id + "|" + i, ErrorCode.CAPACITY_EXCEEDED,
                            "Аудитория «" + r.name + "» вмещает " + r.capacity + " чел., а на уроке «" + e.subject + "» (" + groupsOf(ss) + ") " + ss.students + " чел.",
                            ss.teacher == null ? null : ss.teacher.name, groupsOf(ss), e.subject, r.name, week, d + 1, slots[s].number());
                }
                List<String> gn = new ArrayList<>();
                for (GroupRt g : e.groups) if (ss.groups.contains(g)) gn.add(g.name);
                lessons.add(new Lesson("", week, date, d + 1, DAY_NAMES[d], slots[s].number(),
                        slots[s].start().format(HHMM), slots[s].end().format(HHMM), List.copyOf(gn), ss.subgroup, e.subject,
                        ss.teacher == null ? null : ss.teacher.name, r.name, ss.students));
            }
            e.placedWeek++;
            e.remaining -= ah;
            for (Soft sf : p.softs) {
                boolean teacher = sf.kind().startsWith("преп");
                String text = sf.code().equals("preferred_room")
                        ? "Не удалось использовать предпочтительную аудиторию для " + sf.kind() + " «" + sf.name() + "»."
                        : "Нарушено нестрогое правило/предпочтение «" + sf.code() + "» для " + sf.kind() + " «" + sf.name() + "».";
                ErrorCode code = ErrorCode.SOFT_RULE_VIOLATED;
                agg("soft|" + sf.code() + "|" + sf.kind() + "|" + sf.name(), code, text,
                        teacher ? sf.name() : null, teacher ? null : sf.name(), null, null, week, d + 1, slots[s].number());
            }
        }

        void collectWindows(int week) {
            for (GroupRt g : groups) {
                for (int d : days) {
                    if (gapCount(gMask[g.idx][d]) > 0) {
                        agg("wg|" + g.idx, ErrorCode.WINDOW_GROUP, "У группы «" + g.name + "» остаются «окна» между парами.", null, g.name, null, null, week, d + 1, null);
                    }
                }
            }
            for (TeacherRt t : teachers) {
                for (int d : days) {
                    if (gapCount(tMask[t.idx][d]) > 0) {
                        agg("wt|" + t.idx, ErrorCode.WINDOW_TEACHER, "У преподавателя «" + t.name + "» остаются «окна» между парами.", t.name, null, null, null, week, d + 1, null);
                    }
                }
            }
        }

        // ------------------------------------------------------------------ итоги

        void finish() {
            // не размещённые пары
            for (Event e : events) {
                if (e.skip) continue;
                int left = e.remaining / ah;
                if (left > 0) {
                    String reasons = e.fails.entrySet().stream()
                            .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue())).limit(2)
                            .map(en -> en.getKey().text).reduce((a, b) -> a + "; " + b).orElse("нет подходящего времени");
                    String tn = e.sessions.stream().filter(x -> x.teacher != null).map(x -> x.teacher.name).distinct().reduce((a, b) -> a + ", " + b).orElse(null);
                    add(ErrorCode.LESSON_UNPLACED, "Не размещено пар: " + left + " — «" + e.subject + "», группы " + names(e.groups)
                                    + (tn == null ? "" : ", преподаватель " + tn) + ". Основные причины: " + reasons + ".",
                            tn, names(e.groups), e.subject, null, null, null, null, S_ASSIGN, e.firstRow);
                } else if (e.remaining > 0 && !timedOut) {
                    add(ErrorCode.ODD_HOURS_REMAINDER, "Остаток нагрузки по «" + e.subject + "» (" + names(e.groups) + ") — " + e.remaining
                                    + " ак.ч — не образует целой пары и не размещён.",
                            null, names(e.groups), e.subject, null, null, null, null, S_LOAD, 0);
                }
            }
            for (Map.Entry<String, Agg> en : aggs.entrySet()) {
                Agg a = en.getValue();
                String when = a.week == null ? "" : ", впервые — неделя " + a.week + (a.day != null ? ", " + DAY_NAMES[a.day - 1] : "") + (a.slot != null ? ", пара " + a.slot : "");
                String msg = a.text + " Случаев: " + a.count + when + ".";
                errors.add(new ScheduleError(a.code.defaultSeverity(), a.code, msg, a.teacher, a.group, a.subject, a.room, a.week, a.day, a.slot, a.sheet, a.row));
            }
        }

        List<Lesson> finalLessons() {
            List<Lesson> r = new ArrayList<>(lessons);
            r.sort(Comparator.comparingInt(Lesson::week).thenComparingInt(Lesson::day).thenComparingInt(Lesson::slot)
                    .thenComparing(l -> l.groups().get(0)).thenComparing(Lesson::subject)
                    .thenComparing(l -> l.subgroup() == null ? "" : l.subgroup()));
            List<Lesson> out = new ArrayList<>(r.size());
            int i = 0;
            for (Lesson l : r) {
                out.add(new Lesson(String.format("L%05d", ++i), l.week(), l.date(), l.day(), l.dayName(), l.slot(), l.start(), l.end(),
                        l.groups(), l.subgroup(), l.subject(), l.teacher(), l.room(), l.students()));
            }
            return Collections.unmodifiableList(out);
        }
    }
}
