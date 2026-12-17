package college.schedule;

import college.schedule.ScheduleAlgorithm.*;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.LocalTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

class ScheduleAlgorithmTest {

    private ScheduleAlgorithm algorithm;

    @BeforeEach
    void setUp() {
        algorithm = new ScheduleAlgorithm();
    }

    // Вспомогательный метод: базовые слоты времени пар
    private List<TimeSlot> defaultSlots() {
        return List.of(
                new TimeSlot(1, LocalTime.of(9, 0), LocalTime.of(10, 30)),
                new TimeSlot(2, LocalTime.of(10, 40), LocalTime.of(12, 10)),
                new TimeSlot(3, LocalTime.of(12, 40), LocalTime.of(14, 10))
        );
    }

// Пограничные случаи и некорректные данные

    @Test
    @DisplayName("Пустые входные листы возвращают Status.ERROR и код INPUT_EMPTY")
    void shouldReturnErrorWhenInputIsEmpty() {
        ScheduleInput emptyInput = new ScheduleInput(
                null, null, null, null, null, null, null, null, null, null
        );

        ScheduleResult result = algorithm.generate(emptyInput);

        assertEquals(Status.ERROR, result.status());
        assertTrue(result.schedule().isEmpty());
        assertTrue(result.errors().stream().anyMatch(e -> e.code() == ErrorCode.INPUT_EMPTY));
    }

    @Test
    @DisplayName("Перегрузка преподавателя фиксируется кодом TEACHER_OVERLOAD и статусом PARTIAL")
    void shouldDetectTeacherOverload() {
        // Преподаватель доступен только 1 пару в неделю а нагрузка 2 пары
        ScheduleInput input = new ScheduleInput(
                defaultSlots(),
                List.of(new Group("1ПР-26", 1, "Программирование", 25, 2)),
                List.of(),
                List.of(new Subject("Математика", "Обычная", 2)),
                List.of("Иванов И.И."),
                List.of(new Room("101", 30, "Обычная", 2)),
                List.of(new Workload(1, "Математика", 4, 2)),
                List.of(new Assignment("1ПР-26", "Математика", null, "Иванов И.И.", null, 2)),
                List.of(new Availability("Иванов И.И.", 1, LocalTime.of(9, 0), LocalTime.of(10, 30), AvailabilityType.AVAILABLE, 2)),
                List.of()
        );

        ScheduleResult result = algorithm.generate(input, Options.defaults().withWeeks(1));

        assertEquals(Status.PARTIAL, result.status());
        assertTrue(result.errors().stream().anyMatch(e -> e.code() == ErrorCode.TEACHER_OVERLOAD));
        assertTrue(result.errors().stream().anyMatch(e -> e.code() == ErrorCode.LESSON_UNPLACED));
    }

// Инварианты жестких ограничений h1-h2 и подгруппы

    @Test
    @DisplayName("Проверка инвариантов h1/h4: нет накладывания аудиторий, преподавателей, групп и соблюдена доступность")
    void shouldRespectHardConstraintsH1toH4() {
        ScheduleInput input = new ScheduleInput(
                defaultSlots(),
                List.of(
                        new Group("1ПР-26", 1, "ИС", 25, 2),
                        new Group("2ПР-25", 2, "ИС", 24, 3)
                ),
                List.of(),
                List.of(
                        new Subject("Физика", "Обычная", 2),
                        new Subject("Информатика", "Компьютерная", 3)
                ),
                List.of("Петров П.П.", "Сидоров С.С."),
                List.of(
                        new Room("101", 30, "Обычная", 2),
                        new Room("202", 30, "Компьютерная", 3)
                ),
                List.of(
                        new Workload(1, "Физика", 2, 2),
                        new Workload(2, "Физика", 2, 3),
                        new Workload(1, "Информатика", 2, 4)
                ),
                List.of(
                        new Assignment("1ПР-26", "Физика", null, "Петров П.П.", null, 2),
                        new Assignment("2ПР-25", "Физика", null, "Петров П.П.", null, 3),
                        new Assignment("1ПР-26", "Информатика", null, "Сидоров С.С.", null, 4)
                ),
                // Петров недоступен в понедельник
                List.of(new Availability("Петров П.П.", 1, null, null, AvailabilityType.UNAVAILABLE, 2)),
                List.of()
        );

        ScheduleResult result = algorithm.generate(input, Options.defaults().withWeeks(2));

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(6, result.schedule().size());

        Set<String> roomSlots = new HashSet<>();
        Set<String> teacherSlots = new HashSet<>();
        Set<String> groupSlots = new HashSet<>();

        for (Lesson l : result.schedule()) {
            String timeKey = l.week() + "-" + l.day() + "-" + l.slot();

            //Одна аудитория не занята двумя уроками одновременно
            assertTrue(roomSlots.add(timeKey + "|" + l.room()), "Конфликт аудитории: " + l);

            //Один преподаватель не ведёт два урока одновременно
            assertTrue(teacherSlots.add(timeKey + "|" + l.teacher()), "Конфликт преподавателя: " + l);

            //Одна группа не имеет двух уроков одновременно
            for (String g : l.groups()) {
                assertTrue(groupSlots.add(timeKey + "|" + g), "Конфликт группы: " + l);
            }

            //Петров не поставлен вести в понедельник
            if ("Петров П.П.".equals(l.teacher())) {
                assertNotEquals(1, l.day(), "Петров поставлен в недоступный день: " + l);
            }
        }
    }

    @Test
    @DisplayName("Подгруппы одной группы по английскому ставятся параллельно в один слот но в разные аудитории")
    void shouldScheduleSubgroupsInParallel() {
        ScheduleInput input = new ScheduleInput(
                defaultSlots(),
                List.of(new Group("1ПР-26", 1, "ИС", 26, 2)),
                List.of(
                        new Subgroup("1ПР-26", "Английский язык", "Подгруппа 1", 13, 2),
                        new Subgroup("1ПР-26", "Английский язык", "Подгруппа 2", 13, 3)
                ),
                List.of(new Subject("Английский язык", "Обычная", 2)),
                List.of("Смирнова А.А.", "Кузнецова Б.Б."),
                List.of(
                        new Room("301", 15, "Обычная", 2),
                        new Room("302", 15, "Обычная", 3)
                ),
                List.of(new Workload(1, "Английский язык", 2, 2)),
                List.of(
                        new Assignment("1ПР-26", "Английский язык", "Подгруппа 1", "Смирнова А.А.", null, 2),
                        new Assignment("1ПР-26", "Английский язык", "Подгруппа 2", "Кузнецова Б.Б.", null, 3)
                ),
                List.of(),
                List.of()
        );

        ScheduleResult result = algorithm.generate(input, Options.defaults().withWeeks(1));

        assertEquals(Status.SUCCESS, result.status());
        assertEquals(2, result.schedule().size());

        Lesson first = result.schedule().get(0);
        Lesson second = result.schedule().get(1);

        //Обе подгруппы идут в одну неделю день и пару но у разных педагогов и в разных аудиториях
        assertEquals(first.week(), second.week());
        assertEquals(first.day(), second.day());
        assertEquals(first.slot(), second.slot());
        assertNotEquals(first.room(), second.room());
        assertNotEquals(first.teacher(), second.teacher());
    }
}



