# Генератор учебного расписания 

Программа для автоматического составления расписания занятий на семестр на основе входных данных в формате Excel (`.xlsx`). Алгоритм учитывает занятость аудиторий и преподавателей приоритет деления групп на подгруппы (английский язык с его уровнями) и минимизирует окна в расписании.

## Технический стек
* **Язык:** Java 17+
* **Веб-фреймворк:** Javalin
* **Работа с Excel:** Apache POI
* **Тестирование:** JUnit 5

## Требования для запуска
* Установленный **JDK 17** и выше
* **Maven** 
* Для использования не-техническими сотрудниками рекомендуется установка программы Postman с оффициального сайта, веб интерфейс находиться в разработке.. (см. вкладку Project)

## Запуск проекта

1. Клонируйте репозиторий:
   ```bash
   git clone <https://github.com/Asimov-s-Lawbringer/Java-Practice-College-orchestration-custom-kernel>
   ```

2. Запустите сервер:
   ```bash
   mvn clean compile exec:java
   ```
   Сервер запустится по адресу: `http://localhost:8080`

3. Запуск автотестов:
   ```bash
   mvn test
   ```

## Использование API

### Проверка состояния сервера ("ok"- true/false)
* **Эндпоинт:** `POST /api/health`

### Генерация расписания
* **Эндпоинт:** `POST /api/schedule/generate`
* **Формат запроса:** `multipart/form-data` (поле `file` с документом `.xlsx`) Примечание: устаревший формат xls не подойдет
* **Пример тестового входного файла:** лежит в папке [`Входные данные.xlsx`](javaproject\backend\backend_IDEA\src\main\resources\Входные данные.xlsx)

Пример запроса через `curl`:
```bash
curl -X POST http://localhost:8080/api/schedule/generate \
  -F "file=@путь/к/файлу.xlsx"
```

## Документация проекта
* [Требования, User Stories и архитектура](https://drive.google.com/drive/folders/1Uv8-XHyusUyMSWW7Ud7-UqObx_FRfCUj?usp=sharing) 
* [Контракт API](https://drive.google.com/drive/folders/1Uv8-XHyusUyMSWW7Ud7-UqObx_FRfCUj?usp=sharing) 
* [Kanban-доска и Product Backlog](https://github.com/users/Asimov-s-Lawbringer/projects/3/views/1)
