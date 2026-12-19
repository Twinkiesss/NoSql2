# Library Events Service 
##  Содержание
- [Технологии](#технологии)
- [Запуск](#запуск)
- [Учётные записи и роли](#учётные-записи-и-роли)
- [Права пользователей](#права-пользователей)
- [Жизненный цикл заявки](#жизненный-цикл-заявки)
- [Заявки: фильтрация, сортировка и страницы](#заявки-фильтрация-сортировка-и-страницы)
- [Статистика](#статистика)
- [Каталог книг](#каталог-книг)
- [Основные API](#основные-api)
- [Хранилища](#хранилища)
- [Лабораторная работа №3 — ScyllaDB (wide-column)](#лабораторная-работа-3--scylladb-wide-column)
    - [1. Кластер из трёх узлов](#1-кластер-из-трёх-узлов)
    - [2. Модель данных и обоснование](#2-модель-данных-и-обоснование)
    - [3. API журнала](#3-api-журнала)
    - [4. Эксперимент QUORUM и ALL](#4-quorum-и-all)
    - [5. Эксперимент Отказ узла и hinted handoff](#5-отказ-узла-и-hinted-handoff)
    - [6. Эксперимент SSTable: структура и содержимое](#6-sstable-структура-и-содержимое)
    - [7. Нагрузочный эксперимент](#7-нагрузочный-эксперимент)
- [Вариант №1633 — JanusGraph поверх существующего проекта](#вариант-1633--janusgraph-поверх-существующего-проекта)
- [Подробная сводка по графовой части (JanusGraph)](#подробная-сводка-по-графовой-части-janusgraph)
    - [1. Место графа в архитектуре](#1-место-графа-в-архитектуре)
    - [2. Схема графа](#2-схема-графа)
    - [3. Синхронизация и сверка](#3-синхронизация-и-сверка)
    - [4. Наследование прав и обходы](#4-наследование-прав-и-обходы)
    - [5. REST API графа](#5-rest-api-графа)
    - [6. Настройки ScyllaDB и согласованности](#6-настройки-scylladb-и-согласованности)
    - [7. Эксперимент с глубоким обходом](#7-эксперимент-с-глубоким-обходом)
    - [8. Ограничения и что стоит доработать](#8-ограничения-и-что-стоит-доработать)
    - [9. Проведённый эксперимент по эффективности](#9-проведённый-эксперимент-по-эффективности)

## Технологии

- Java 17, Spring Boot 3.2, Maven
- Spring Security, HTTP Basic Auth
- Spring Data JPA, PostgreSQL 16
- Etcd 3.5 для временных заявок
- Spring Cache для событий и настроек пользователя
- JUnit 5, Testcontainers

## Запуск

   ```powershell
   docker compose up -d
mvn clean package    
mvn spring-boot:run
   ```

5. Откройте `http://localhost:8081`.

PostgreSQL доступен на `localhost:5432`, Etcd — на `localhost:2379`.

## Учётные записи и роли

При первом запуске автоматически создаётся администратор:

- User ID: `admin`
- Пароль: `admin123`
- Роль: `ADMIN`

Обычная регистрация создаёт пользователя с ролью `USER` (читатель). Перед использованием в реальной среде обязательно измените пароль администратора. Это можно сделать переменными окружения до запуска приложения:

```powershell
$env:APP_ADMIN_USER="admin"
$env:APP_ADMIN_PASSWORD="ваш_сложный_пароль"
mvn spring-boot:run
```

Если администратор с таким ID уже существует в БД, приложение повышает его роль до `ADMIN`, но не перезаписывает его пароль.

## Права пользователей

| Действие | Администратор | Читатель |
|---|---:|---:|
| Просматривать каталог | Да | Да |
| Добавлять / удалять книги | Да | Нет |
| Создавать заявку | Да | Да |
| Просматривать заявки | Все | Только свои |
| Выдавать книгу (`PENDING → CONFIRMED`) | Да | Нет |
| Отменять заявку `PENDING` | Любую | Только свою |
| Принимать возврат (`CONFIRMED → COMPLETED`) | Да | Нет |
| Смотреть статистику заявок | Да | Нет |

Права проверяются на сервере, а не только скрытием кнопок в интерфейсе.

## Жизненный цикл заявки

1. Администратор или читатель создаёт заявку. Она всегда создаётся со статусом `PENDING`.
2. При создании заявки один доступный экземпляр резервируется атомарным SQL-обновлением. Поэтому параллельные заявки не могут зарезервировать один и тот же последний экземпляр.
3. Администратор выдаёт книгу: `PENDING → CONFIRMED`.
4. Администратор принимает книгу обратно: `CONFIRMED → COMPLETED`, экземпляр снова становится доступным.
5. Читатель может отменить только собственную заявку в статусе `PENDING`; администратор может отменить любую заявку `PENDING`. При отмене резерв снимается.
6. Отменённые заявки не удаляются — они остаются в истории и статистике.

## Заявки: фильтрация, сортировка и страницы

`GET /api/orders/page` принимает параметры:

- `status` — `PENDING`, `CONFIRMED`, `COMPLETED`, `CANCELLED` (необязательный);
- `page` — номер страницы с нуля;
- `size` — размер страницы (1–100);
- `sort` — `createdAt`, `updatedAt`, `status`, `userId`, `eventId`;
- `direction` — `asc` или `desc`.

Для читателя сервер автоматически ограничивает результат его собственными заявками. Администратор получает заявки всех пользователей.

## Статистика

Администратор видит раскрываемый блок статистики. Запрос к БД выполняется только при первом раскрытии. Результат кэшируется в памяти приложения на 30 секунд. Кнопка «Обновить из БД» принудительно пересчитывает статистику.

Endpoint: `GET /api/statistics/orders?refresh=false|true` (только ADMIN).

## Каталог книг

У книги есть рейтинг от 0 до 5, список жанров, `schemaVersion` и `lastChangedAt`. Жанры передаются массивом строк, в форме интерфейса вводятся через запятую.

## Основные API

- `POST /api/auth/register` — регистрация читателя
- `POST /api/auth/login` — проверка учётных данных
- `GET /api/auth/me` — текущий пользователь и роль
- `GET /api/events` — каталог
- `POST /api/events` — создать книгу (ADMIN)
- `GET /api/orders` — заявки текущего пользователя или все заявки администратора
- `GET /api/orders/page` — фильтрация, сортировка, пагинация
- `POST /api/orders` — создать заявку (ADMIN и USER)
- `PUT /api/orders/{id}/status?status=CONFIRMED|CANCELLED` — выдать или отменить (ADMIN); читателю разрешена только отмена своей PENDING-заявки
- `POST /api/orders/{id}/return` — принять возврат (ADMIN)
- `GET /api/statistics/orders` — статистика (ADMIN)
- `/api/temp-requests` — временные заявки в Etcd

## Хранилища

- PostgreSQL: книги, пользователи, настройки, заявки и жанры.
- Etcd: временные заявки с автоматическим истечением lease.
- Кэш Spring: часто запрашиваемые книги и настройки; статистика заявок имеет TTL 30 секунд.


---

# Лабораторная работа №3 — ScyllaDB (wide-column)

В третьей лабораторной добавлен журнал действий пользователей в ScyllaDB. Существующие PostgreSQL, Etcd, CouchDB, кэш и CRUD API не заменяются. Запись действия по-прежнему сохраняется в CouchDB, а затем дополнительно отправляется в ScyllaDB. Если ScyllaDB временно недоступна, ошибка журналирования фиксируется в логе и не ломает CRUD-запросы первых лабораторных.

## 1. Кластер из трёх узлов

Требуется Docker с доступной памятью. Кластер использует replication factor 3 и NetworkTopologyStrategy для `datacenter1`. В `docker-compose.yml` Scylla-узлы запускаются с `--reactor-backend epoll`, чтобы не зависеть от лимита `/proc/sys/fs/aio-max-nr` в Docker Desktop/WSL2; если на вашей машине используется linux-aio и контейнер падает с `Could not setup Async I/O`, дополнительно выполните `wsl -d docker-desktop sysctl -w fs.aio-max-nr=1048576` и перезапустите Scylla-контейнеры.

```powershell
docker compose up -d postgres etcd couchdb1 couchdb2 scylla1 scylla2 scylla3
docker compose ps
```

Дождитесь готовности узлов. Проверка:

```powershell
docker exec library-scylla1 nodetool status
docker exec library-scylla1 cqlsh -e "DESCRIBE KEYSPACES"
```

В выводе `nodetool status` должны отображаться три узла со статусом `UN`. Если узел ещё присоединяется, подождите и повторите проверку. Запуск приложения:

```powershell
mvn clean package
mvn spring-boot:run
```

Настройки подключения задаются через `SCYLLA_CONTACT_POINT`, `SCYLLA_PORT`, `SCYLLA_DATACENTER`, `SCYLLA_KEYSPACE`, `SCYLLA_BUCKET_COUNT` и `SCYLLA_CONSISTENCY`.

## 2. Модель данных и обоснование

Все таблицы ориентированы на конкретные запросы; `ALLOW FILTERING` не используется. Время хранится в UTC.

* `action_by_object_bucket` — обязательный запрос: история действий над объектом за интервал времени.
* `action_by_user_bucket` — история действий пользователя за интервал.
* `action_by_type_bucket` — поиск действий определённого типа за интервал.

В каждой таблице partition key включает дату бакета и хеш идентификатора (а также исходный идентификатор для защиты от коллизий хеша). Размер бакета по числу хеш-корзин по умолчанию равен 16 (`SCYLLA_BUCKET_COUNT`). В таблице объекта ключ партиции: `(bucket_date, object_hash, object_id)`. Clustering columns: `event_time DESC, event_id ASC`; это обеспечивает чтение новых событий первыми и детерминированный порядок при совпадении времени. В таблицах пользователя и типа действия используются аналогичные составные ключи.

Денормализация нужна потому, что ScyllaDB эффективно читает данные по известному partition key. Отдельные таблицы под три шаблона чтения позволяют не фильтровать всю таблицу и не применять `ALLOW FILTERING`. Запись одного действия выполняет три INSERT — по одному в каждую проекцию.

## 3. API журнала

Все endpoints доступны администратору:

* `GET /api/action-history/object/{objectId}?from=2026-11-01T00:00:00Z&to=2026-11-08T23:59:59Z&page=0&size=50` — обязательная история объекта за период, от новых событий к старым.
* `GET /api/action-history/user/{userId}?from=2026-11-01&to=2026-11-08&page=0&size=50`
* `GET /api/action-history/type/VIEW?from=2026-11-01&to=2026-11-08&page=0&size=50`
* `GET /api/action-history/health` — состояние подключения ScyllaDB.

Поддерживаемые автоматически записываемые действия: `CREATE`, `UPDATE`, `DELETE`, `VIEW`. Параметры `page` и `size` задают постраничное чтение. Сервер ограничивает `size` диапазоном 1–200.

## 4. QUORUM и ALL
Эксперимент выполняется **напрямую в Scylla** через Python-драйвер (`cassandra-driver`), без HTTP/Spring/CouchDB — чтобы исключить накладные расходы приложения и измерить **чистую** задержку и пропускную способность хранилища. Write и read **симметричны**: `OpCount` отдельных операций каждого типа.
возможно понадобится выполнить команду в powershell

Возможно, потребуется увеличить лимит AIO в WSL2 (иначе Scylla-узлы падают с `Could not setup Async I/O`):
```powershell
wsl -d docker-desktop sysctl -w fs.aio-max-nr=1048576
```
Сборка и запуск:
```powershell
mvn clean package -DskipTests
docker compose down
docker compose up -d --build
```
### Провдение эксперимента
1) запуск скрипта:
```powershell
.\scylla-consistency-raw.ps1 -OpCount 200 -Runs 30
```
- OpCount — число операций одного типа (write или read) в одном прогоне. По умолчанию 200.

- Runs — число прогонов на каждый CL. По умолчанию 30.
  

Скрипт последовательно выполняет:

- Runs прогонов (write + read) с CONSISTENCY QUORUM

- Runs прогонов (write + read) с CONSISTENCY ALL

Для каждого прогона создаётся свежий objectId — чтобы read всегда читал одинаковое число событий и не накапливал данные между прогонами.

По завершении формируются два файла:
- consistency-results-2.csv — детализация по каждому прогону;

- consistency-summary-2.csv — сводка: медиана и среднее по прогонам.

### Результаты:

| Режим | Запись, оп/с | Чтение, оп/с | Ср. задержка записи, мс | Ср. задержка чтения, мс | P95 записи, мс | P95 чтения, мс | Доступность, % |
|---|---:|---:|---:|---:|---:|---:|---:|
| QUORUM | 1832,96 | 689,02 | 0,53 | 1,45 | 0,88 | 2,14 | 100,00 |
| ALL   | 1645,76 | 630,89 | 0,59 | 1,58 | 0,82 | 2,20 | 100,00 |
| **Δ** | **−10,2%** | **−8,4%** | **+11,3%** | **+9,0%** | **−6,8%** | **+2,8%** | **0** |

### Выводы
- **Запись.** ALL медленнее (1646 vs 1833 оп/с, −10%) и с большей средней задержкой (0,59 vs 0,53 мс, +11%) — ждёт ответа от всех 3 реплик, а не от 2. По p95 разница в пределах шума.
- **Чтение.** ALL медленнее (631 vs 689 оп/с, −8%), задержка выше (1,58 vs 1,45 мс, +9%), p95 +3%. Чтение дольше записи, т.к. возвращает всю партицию (200 событий), а не одну строку

# 5 Отказ узла и Hinted Handoff в ScyllaDB

## Цель эксперимента

Проверить, продолжит ли кластер принимать записи при временном отказе одного узла и восстановит ли отключённая реплика пропущенные изменения после возвращения.

## Конфигурация стенда

| Параметр | Значение |
|---|---|
| Количество узлов | 3 |
| Replication Factor (RF) | 3 |
| Уровень согласованности | QUORUM |
| ScyllaDB | 5.4 |
| Запуск | Docker Compose |

Скрипт требует, чтобы в `docker-compose.yml` был установлен `SCYLLA_CONSISTENCY=QUORUM`, а в `nodetool status` отображались три узла в состоянии `UN`.

## Запуск

```powershell
# Обычный прогон — 1000 записей без предварительной очистки
.\scylla-failover.ps1

# Прогон с очисткой таблиц (результат от 0 до 1000)
.\scylla-failover.ps1 -TruncateBefore

# Прогон со строгой проверкой Hinted Handoff через sync point
.\scylla-failover.ps1 -TruncateBefore -StrictHintCheck
```

## Методика

1. Проверили исходное состояние кластера: три узла доступны, у каждого статус `UN`.
2. Сняли исходное количество записей через `COUNT(*)` на всех трёх узлах, а также проверили `nodetool netstats`.
3. Остановили третий узел:

   ```bash
   docker stop library-scylla3
   ```

4. Дождались перехода третьего узла в состояние `DN`. Два остальных узла продолжили работу.
5. Пока третий узел был отключён, записали 1000 событий через `POST /api/action-history/benchmark` с уровнем согласованности QUORUM.
6. Проверили состояние hints через доступные средства диагностики. При использовании `-StrictHintCheck` создали sync point для третьего узла.
7. Запустили третий узел:

   ```bash
   docker start library-scylla3
   ```

8. Дождались возвращения третьего узла в состояние `UN` и готовности CQL.
9. Дождались доставки накопленных изменений и завершения sync point.
10. Повторно проверили количество записей на всех трёх узлах и сравнили результаты.

## Проблемы и их решение

### Ошибка запуска ScyllaDB: `Could not setup Async I/O`

При запуске узлов могла появляться ошибка:

```text
Could not setup Async I/O
```

Решение — увеличить лимит AIO в WSL2:

```powershell
wsl -d docker-desktop sysctl -w fs.aio-max-nr=1048576
```

После этого повторно запускали контейнеры и проверяли их состояние.

### Уровень согласованности

Для эксперимента необходим QUORUM. При RF=3 для успешной записи достаточно подтверждения от двух реплик. Поэтому при отключении одной реплики запись продолжает выполняться.

При использовании `ALL` операция не сможет завершиться, пока недоступна хотя бы одна из трёх реплик.

### Проверка Hinted Handoff

Первоначальная проверка `system.hints` показывала ноль. Учли, что в ScyllaDB 5.4 hints хранятся в файлах на диске, а не обязательно отображаются как обычные строки CQL-таблицы. Поэтому нулевое значение `system.hints` само по себе не доказывает отсутствие hints.

Для более надёжной проверки использовали sync point REST API. Во время восстановления состояние изменялось:

```text
SYNC_POINT_CREATE → IN_PROGRESS → DONE
```

Это позволило проверить, что доставка изменений на вернувшийся узел завершилась.

### Проверка восстановления данных

После возврата узла сравнили количество записей на всех трёх репликах. Третий узел догнал остальные без ручного `nodetool repair`.

## Результаты

Прогон с `-TruncateBefore`: 1000 событий, третий узел ScyllaDB отключён во время записи.

| Момент | scylla1 | scylla2 | scylla3 | Состояние кластера |
|---|---|---|---|---|
| До отказа | 0 | 0 | 0 | 3 × UN |
| Во время отказа | 0 | 0 | DN | 2 UN + 1 DN |
| После записи 1000 событий | 1000 | 1000 | DN | 2 UN + 1 DN |
| После восстановления | 1000 | 1000 | 1000 | 3 × UN |

Результат эксперимента:
Показатель	Результат
Записано событий	1000
Время записи	4706,8 мс
Пропускная способность	212,46 оп/с
Доступные узлы	2 из 3
Ошибки записи	0

Запись успешно завершилась, несмотря на отказ одного узла.

Проверка чтения при отказе узла
Пока третий узел оставался выключенным, проверили чтение записанных событий.

Результаты:
Показатель	Результат
Прочитано событий	100
Время чтения	179,5 мс
Средняя задержка	156,41 мс
P95	156,41 мс
Пропускная способность	557,09 оп/с
Ошибки	0
Доступность	100%

- Запись при одном отключённом узле: `written=1000`, пропускная способность — **343 события/с**.
- `system.hints = 0` на живых узлах — не является доказательством отсутствия hints (ScyllaDB 5.4 хранит их в файлах на диске).
- При строгой проверке через sync point зафиксирован переход `IN_PROGRESS → DONE`.
- После восстановления количество записей на `scylla3` совпало с `scylla1` и `scylla2`: **1000**.
- Для восстановления данных не потребовался ручной `nodetool repair`.
- Время восстановления узла и доставки hints записывается в `failover-timings.txt`.

## Выводы

- При отказе одной из трёх реплик (RF=3) запись с QUORUM продолжается, поскольку два из трёх узлов остаются доступны.
- Координатор получает необходимое количество подтверждений. Для недоступной реплики сохраняются hints — сведения о пропущенных изменениях.
- После возвращения узла ScyllaDB доставляет ему накопленные изменения с помощью Hinted Handoff.
- Совпадение количества записей на всех трёх узлах после восстановления подтвердило успешную синхронизацию в проведённом эксперименте.
- В ScyllaDB 5.4 значение `system.hints` не следует использовать как единственный показатель наличия hints. Для проверки подходят `nodetool netstats` и sync point REST API.
- Hinted Handoff ограничен параметром `max_hint_window_in_ms` (по умолчанию **3 часа**). Если узел отсутствует дольше допустимого окна, hints могут быть удалены, и для восстановления согласованности потребуется `nodetool repair`.
- `tpstats` (например, `Large messages Completed`) показывает накопительные счётчики межузлового трафика, а не количество hints. Поэтому этот показатель нельзя использовать как прямое подтверждение доставки hints.





## 6. SSTable: структура и содержимое

### Компоненты SSTable

После `nodetool flush` в каталоге таблицы лежит набор файлов с одним префиксом:

- `Data.db` — сами данные (partition key, clustering, значения ячеек);
- `Index.db` — индекс партиций (где партиция лежит в Data.db);
- `Summary.db` — сводный индекс для быстрого поиска;
- `Filter.db` — Bloom filter («есть ли партиция в этом файле?»);
- `Statistics.db` — метаданные (min/max timestamp, размер, tombstone stats);
- `CompressionInfo.db` — параметры сжатия (LZ4);
- `TOC.txt` — список компонентов;
- `Scylla.db` — Scylla-специфичные метаданные.

### Содержимое (scylla sstable dump-data)

Partition key: `2026-11-20:14:failover-object-001` — это `(bucket_date, object_hash, object_id)`.
Clustering: `2026-11-20T12:05:25.282Z:b800fc80-...` — это `(event_time, event_id)`.
Ячейки: `action = "VIEW"`, `user_id = "bench-user"`.
Строки идут по убыванию времени (`12:05:25.282 → 12:05:25.280 → …`) — как задано в `CLUSTERING ORDER BY (event_time DESC, event_id ASC)`.

### Типы ключей (scylla sstable dump-statistics)

- partition key: `(date, int, text)` — совпадает со схемой;
- clustering: `(timestamp DESC, text ASC)` — совпадает со схемой;
- обычные колонки: `action`, `user_id`.

### Статистика (nodetool tablestats)

1 SSTable, 1 partition, сжатие ~32% (ratio 0.675), Bloom filter без ложных срабатываний, tombstone'ов нет.

### Вывод

SSTable — неизменяемый файл: каждый flush/compaction создаёт новый `Data.db`, старый не меняется. Обновления и удаления — это новые SSTable + tombstone-маркеры, физически они удаляются при compaction. Partition key, clustering и порядок строк в `dump-data` совпадают со схемой таблицы.

# 7-нагрузочный-эксперимент

## 1. Методика
Цель — поиск зоны насыщения системы (точки, где рост параллельных запросов перестаёт давать прирост throughput). Использована закрытая модель нагрузки в **Grafana k6**.

**Как проводился эксперимент:**
- **Сбор нагрузки (`scylla-benchmark.js`):**
  - **Модель:** Закрытая модель нагрузки (closed model). k6 поддерживает заданное число параллельных виртуальных пользователей (VU) — каждый VU отправляет запрос, дожидается ответа и сразу отправляет следующий. Это позволяет удерживать стабильную конкуренцию.
  - **Профиль (Stages):** Исполнитель `ramping-vus`. Нагрузка наращивается ступенчато: `1 → 2 → 3 → 5 → 10 → 15 → 20 → 25` VU.
  - **Длительность:** Каждая ступень длится 70 секунд: 10 секунд уходит на плавный разгон до целевого числа VU (ramp), а следующие 60 секунд идёт чистый замер (measure). В начале прогона добавлено 20 секунд прогрева на 1 VU (warmup), который исключается из итоговой статистики, чтобы отбросить JIT-компиляцию, прогрев пула соединений и кэшей.
  - **Подготовка:** В фазе `setup` скрипт создаёт уникальный тестовый объект. Если запускается сценарий `read`, скрипт дополнительно предварительно записывает в этот объект 100 событий, чтобы чтение возвращало непустую страницу.
  - **Сценарии:** `write` (POST запись) и `read` (GET история за 7 дней, `size=20`).
- **Обработка данных (`summarize_k6.py`):** сырой CSV от k6 содержит миллионы строк (каждая метрика каждого запроса). Скрипт восстанавливает номера ступеней (stage) по временным меткам и агрегирует данные: считает пропускную способность (ops/s), среднюю задержку, перцентили p50, p95, p99 и долю ошибок для каждой ступени отдельно.
- 
## 2. Запуск
Требуется `k6` и Python.
установка k6:
```powershell
winget install k6 --source winget
```
Запуск тестов
```powershell
k6 run -e SCENARIO=write --out csv=scylla-benchmark-results.csv scylla-benchmark.js
k6 run -e SCENARIO=read --out csv=scylla-benchmark-results-read.csv scylla-benchmark.js
```
Генерация сводки в CSV
```powershell
python summarize_k6.py scylla-benchmark-results.csv write
python summarize_k6.py scylla-benchmark-results-read.csv read
```
Построение графиков 
```powershell
python plot_k6.py scylla-benchmark-summary-write.csv write
python plot_k6.py scylla-benchmark-summary-read.csv read
```
Нагрузка — end-to-end через HTTP: `POST /api/events/{ObjectId}/views`.
Скрипт: `scylla-benchmark.ps1`. Параметры: `-Requests 500 -Warmup 20`.

- **Warm-up** (20 запросов) не учитывается — исключает JIT, connection pool, прогрев кэша.
- **Consistency** берётся из `docker exec library-app printenv SCYLLA_CONSISTENCY` и пишется в CSV.
- **Метрики**: throughput (успешные / длительность), average latency, p95, availability.

> Важно: эндпоинт `/views` пишет в **CouchDB + Scylla** (`eventRepository.saveWithRevision` + `actionService.log`),
> поэтому метрики — **end-to-end по приложению**

### Результаты


| Параллельных запросов (VU) | Запись: Пропускная способность (оп/с) | Запись: Задержка p95 (мс) | Чтение: Пропускная способность (оп/с) | Чтение: Задержка p95 (мс) |
|---:|---:|---:|---:|---:|
| 1  | 13.5 | 113 | 11.8 | 111 |
| 2  | 23.2 | 115 | 22.4 | 110 |
| 3  | 36.5 | 118 | 33.3 | 114 |
| 5  | 53.3 | 215 | 54.5 | 134 |
| 10 | 61.0 | 308 | 81.5 | 195 |
| 15 | 75.5 | 372 | 84.5 | 297 |
| 20 | **87.6** | 414 | **88.0** | 401 |
| 25 | 79.6 | 529 | 84.6 | 483 |



*Уровень ошибок на всех ступенях — 0%.*
**Сценарий записи (write):**
![График Write](zconcurrency%20testing/plot-write.png)

**Сценарий чтения (read):**
![График Read](zconcurrency%20testing/plot-read.png)

## Выводы
- Зона насыщения: VU ≈ 10–15. После этого прирост throughput < 10%, а p95 растёт в 1.5–2 раза.

- Пик производительности: VU = 20 (Write: 87.6 ops/s, Read: 88.0 ops/s). При VU = 25 throughput падает, p95 взлетает до 529 мс — система перегружена.

- Нет отказов: 0% ошибок на всём диапазоне (плавная деградация).

- Узкое место: Оба сценария упираются в одинаковый потолок (~88 ops/s). Следовательно, bottleneck находится в слое приложения (Spring/CouchDB), а не в ScyllaDB (чистая Scylla в п.4 давала 600–1800 ops/s).
- При увеличении нагрузки до 25 VU система не выдаёт ошибок, а плавно деградирует: throughput падает, p95 растёт до 529 мс. Узким местом выступает HTTP-слой (Spring Boot + CouchDB), который ставит запросы в очередь, не давая им «дойти» до ScyllaDB в объёме, достаточном для её перегрузки.

# Вариант №1633 — JanusGraph поверх существующего проекта

## Что сделано
- Сохранены PostgreSQL, CouchDB, etcd, ScyllaDB и все существующие API (лабораторные №1–3).
- Удалён конфликт двух версий Cassandra Java Driver в pom.xml.
- Добавлены зависимости: janusgraph-core, janusgraph-cql (CQL backend), tinkergraph-gremlin (GraphComputer).
- JanusGraph хранит граф в существующем кластере ScyllaDB, отдельный keyspace `library_graph`.
- Добавлена конфигурация JanusGraph (CQL backend, RF=3, QUORUM) и инициализация схемы.
- Созданы типы вершин: User, Role, Permission, Event (+ BenchmarkNode).
- Созданы типы рёбер: HAS_ROLE, INHERITS_ROLE, GRANTS_PERMISSION, CREATED_EVENT (+ BENCHMARK_LINK).
- Созданы composite-индексы `byStableId` (уникальный для вершин), `byEdgeStableId` (для поиска рёбер по `stableId`) и `byBenchmarkRunId`; при старте проверяется их статус `ENABLED` и при необходимости выполняется `REINDEX`. Дубликаты рёбер с одинаковым `stableId` отсекаются синхронизацией (JanusGraph допускает unique-индексы только для вершин).
- `JanusGraphProvider` открывает подключение лениво и инициализирует схему при первом успешном подключении; при недоступной ScyllaDB CRUD-API лабораторных №1–3 продолжают работать, графовые эндпоинты возвращают HTTP 503, а `/api/graph/health` показывает доступность и состояние синхронизации.
- Реализована инкрементальная синхронизация графа из PostgreSQL (пользователи) и CouchDB (события, история действий): upsert по `stableId` батчами по 200 элементов, обновление свойств и рёбер, удаление сирот.
- CouchDB читается постранично через Mango bookmark (`CouchDbClient.findAll`) без лимита 10 000 документов.
- После CRUD-изменений событий и пользователей `GraphAutoSync` запускает отложенную фоновую синхронизацию (debounce 1500 мс), дополнительно работает периодическая синхронизация (по умолчанию раз в 5 минут).
- Наследование прав: ADMIN → LIBRARIAN → USER (транзитивно), вычисление прав одним Gremlin-обходом `HAS_ROLE` → `INHERITS_ROLE` → `GRANTS_PERMISSION`.
- Реализованы обходы на глубину 1 и 2, вычисление унаследованных прав и read-only сверка `/reconcile`.
- Компоненты связности считаются через TinkerGraph + GraphComputer (connectedComponent) с лимитом `janusgraph.components.max-vertices`.
- `profile()` возвращает структурированные шаги и длительности; benchmark глубокого обхода разреженного графа поддерживает `warmup` и серию `runs` с `min/median/mean/p95/max`.
- Автосинхронизация графа при старте приложения (janusgraph.sync-on-startup=true).
- В `pom.xml` зафиксирована `commons-lang3 3.20.0`, совместимая с `commons-configuration2 2.15.1` из JanusGraph 1.2.0.
- Добавлены JUnit 5 тесты на in-memory JanusGraph (`GraphServiceIntegrationTest`) и обработку HTTP-статусов (`GlobalExceptionHandlerTest`): синхронизация и reconcile, права, обходы с направлением, profile, компоненты и лимит, benchmark с очисткой, статистика.

## Новые REST-эндпоинты (/api/graph)
- GET /health — доступность графа и состояние синхронизации (ADMIN)
- POST /sync — инкрементальная синхронизация (upsert по stableId + удаление сирот, ADMIN)
- GET /reconcile — read-only сверка проекции с источниками (ADMIN)
- GET /neighbors?vertexId=&depth=1|2 — обход соседей (ADMIN)
- GET /users/{userId}/permissions — унаследованные права (владелец/ADMIN)
- GET /components — компоненты связности (ADMIN)
- GET /profile?vertexId= — структурированное профилирование обхода и индекса (ADMIN)
- POST /benchmark/deep?vertices=&depth=&runs=&warmup= — эксперимент с глубоким обходом (ADMIN)
- GET /statistics — статистика графа (ADMIN)

## Проверка
1. mvn clean package -DskipTests
2. docker compose up -d --build
3. POST /api/graph/sync
4. GET /api/graph/users/admin/permissions → все 6 прав
5. GET /api/graph/users/<user>/permissions → EVENT_READ
6. GET /api/graph/neighbors?vertexId=user:admin&depth=1|2
7. GET /api/graph/components
8. GET /api/graph/profile?vertexId=user:admin
9. POST /api/graph/benchmark/deep?vertices=1000&depth=900&runs=5&warmup=1 → min/median/p95 и счётчики вершин/рёбер

## Ограничения
- LIBRARIAN — промежуточная роль наследования в графе, не добавлена в enum UserRole.
- JanusGraph 1.2.0 официально тестировался со ScyllaDB 6.2.0; в проекте 5.4.4 — совместимость подтвердить запуском.

---

# Подробная сводка по графовой части (JanusGraph)

## 1. Место графа в архитектуре

Граф — **производная проекция**, а не первичное хранилище. Источники истины остаются прежними:

- PostgreSQL — пользователи (`UserAccount`), их роли и настройки;
- CouchDB — события/книги (`type=event`) и журнал действий (`type=action`);
- Etcd — временные заявки;
- ScyllaDB (keyspace `library_events`) — журнал действий лабораторной №3.

JanusGraph хранит только графовую проекцию в **том же кластере ScyllaDB**, но в отдельном keyspace `library_graph`. CRUD-сервисы лабораторных №1–№3 не переписывались на граф: они по-прежнему работают с PostgreSQL/CouchDB/Etcd/ScyllaDB, а граф обновляется отдельной синхронизацией.

Запуск и конфигурация графа:

- подключение к JanusGraph выполняет `JanusGraphProvider` с бэкендом `storage.backend=cql`; соединение открывается **лениво**, а схема инициализируется при первом успешном открытии;
- если ScyllaDB недоступна, Spring-контекст и CRUD-эндпоинты лабораторных №1–3 всё равно поднимаются; графовые эндпоинты возвращают HTTP 503 с сообщением `GraphUnavailableException`, а `GET /api/graph/health` показывает `available=false`, `lastError` и состояние последней синхронизации;
- параметры подключения задаются переменными окружения `JANUSGRAPH_STORAGE_HOSTNAME`, `JANUSGRAPH_STORAGE_PORT`, `JANUSGRAPH_DATACENTER`, `JANUSGRAPH_KEYSPACE`, `JANUSGRAPH_REPLICATION_FACTOR`, `JANUSGRAPH_READ_CONSISTENCY`, `JANUSGRAPH_WRITE_CONSISTENCY`;
- зависимость `commons-lang3` зафиксирована на версии `3.20.0` через свойство `commons-lang3.version` в `pom.xml`, поскольку `commons-configuration2 2.15.1` из JanusGraph требует API `ObjectUtils.getIfNull`, отсутствующее в версии `3.13.0`, которую по умолчанию подставляет Spring Boot 3.2.0;
- `JanusGraphSchemaInitializer` создаёт property keys (cardinality `SINGLE`), vertex/edge labels и composite-индексы `byStableId` (уникальный для вершин), `byEdgeStableId` (неуникальный индекс рёбер по `stableId`) и `byBenchmarkRunId`; при каждом старте проверяет, что все индексы находятся в статусе `ENABLED`, и восстанавливает незавершённые индексы через `REINDEX`;
- после готовности приложения `GraphProjectionStartup` при `janusgraph.sync-on-startup=true` (по умолчанию) синхронизирует проекцию. Ошибка синхронизации или недоступность ScyllaDB логируется, но не отключает остальные API;
- после CRUD-изменений событий и пользователей `GraphAutoSync` запускает отложенную (debounce, по умолчанию 1500 мс) фоновую синхронизацию; дополнительно раз в `janusgraph.periodic-sync-ms` (по умолчанию 300000 мс, `0` отключает) выполняется страхующая синхронизация;
- синхронизация и графовые чтения координируются `GraphAccessGuard` (`ReentrantReadWriteLock`): запись проекции выполняется под write-lock, чтение (`GraphQueryService`, `reconcile`) — под read-lock, поэтому читатели не видят промежуточное состояние между батчами;
- HTTP-ошибки графа разделены: `GraphUnavailableException` → 503, `ResponseStatusException` сохраняет исходный статус (400/404/413), остальные `RuntimeException` обрабатываются общим обработчиком.

## 2. Схема графа

### Типы вершин

| Label | Смысл | Основные свойства | Пример `stableId` |
|---|---|---|---|
| `User` | пользователь приложения | `stableId`, `sourceId`, `name`, `roleName`, `createdAt` | `user:admin` |
| `Role` | роль в иерархии прав | `stableId`, `code`, `name` | `role:ADMIN` |
| `Permission` | атомарное право | `stableId`, `code`, `name` | `permission:EVENT_READ` |
| `Event` | книга/событие из CouchDB | `stableId`, `sourceId`, `title`, `author`, `category`, `availableCopies`, `schemaVersion`, `createdAt` | `event:<uuid>` |
| `BenchmarkNode` | временная вершина эксперимента | `stableId`, `benchmarkRunId` | `benchmark:<runId>:<i>` |

`BenchmarkNode` — служебный тип для нагрузочного эксперимента; он не является бизнес-сущностью и удаляется после прогона.

### Типы направленных рёбер

| Label | Направление | Смысл | Свойства |
|---|---|---|---|
| `HAS_ROLE` | `User → Role` | назначение роли пользователю | `stableId` |
| `INHERITS_ROLE` | `Role → Role` | наследование прав: `ADMIN → LIBRARIAN → USER` | `stableId` |
| `GRANTS_PERMISSION` | `Role → Permission` | прямое право роли | `stableId` |
| `CREATED_EVENT` | `User → Event` | пользователь создал книгу (из `CREATE`-действия CouchDB) | `stableId` |
| `BENCHMARK_LINK` | `BenchmarkNode → BenchmarkNode` | цепочка для эксперимента с глубоким обходом | `stableId` |

Стабильные идентификаторы вершин хранятся в свойстве `stableId`; для него создан уникальный **composite index** `byStableId` (`buildCompositeIndex()`, `.unique()`), что позволяет искать стартовую вершину через индекс без full scan (`g.V().has('stableId', ...)`). У рёбер также есть детерминированное свойство `stableId` (`has-role:...`, `inherits:...`, `grants:...`, `created-event:...`); для него создан composite-индекс `byEdgeStableId` на `Edge.class`, поэтому синхронизация ищет рёбра по индексу. JanusGraph допускает unique-индексы только на вершинах, поэтому уникальность `stableId` рёбер обеспечивается логикой синхронизации (дубликаты удаляются в фазе очистки). Property keys объявлены с `Cardinality.SINGLE`; строгие property constraints на уровне label не задавались.

## 3. Синхронизация и сверка

Текущая реализация (`GraphProjectionService.synchronize()`) выполняет **инкрементальный upsert без удаления всего графа**:

1. Читает всех пользователей из PostgreSQL (`userRepository.findAll()`).
2. Читает все события из CouchDB (`CouchDbEventRepository.findAll()`) с постраничным обходом через Mango bookmark (`CouchDbClient.findAll`) без жёсткого лимита 10 000 документов.
3. Читает все документы действий `type=action` из CouchDB также постранично.
4. Строит ожидаемую модель графа (роли `USER`/`LIBRARIAN`/`ADMIN`, права, пользователи, события, наследование, выдачи прав, `CREATED_EVENT` по `CREATE`-действиям).
5. Применяет изменения к JanusGraph батчами по 200 элементов без `g.V().drop()`:
   - фаза вершин: ищет существующую вершину по индексу `byStableId`, создаёт отсутствующие, обновляет изменившиеся свойства, удаляет устаревшие свойства, пересоздаёт вершину при несовпадении label;
   - фаза рёбер: ищет ребро по индексу `byEdgeStableId`, создаёт отсутствующие рёбра между вершинами по `stableId`, исправляет label/концы при расхождении; дубликаты `stableId` рёбер удаляются в фазе очистки;
   - фаза очистки: удаляет лишние/дублирующиеся доменные рёбра и вершины-сироты (служебные `BenchmarkNode`/`BENCHMARK_LINK` не затрагиваются);
   - каждая батч-транзакция завершается `commit()`, при ошибке выполняется `rollback()`.
6. Возвращает сводку: `status`, `synchronizedAt`, `syncMode=incremental-upsert`, `durationMs`, количество исходных пользователей/событий/действий, итоговые `vertices`/`edges`, а также `createdVertices`, `updatedVertices`, `deletedVertices`, `createdEdges`, `deletedEdges`, `createdEventRelations`, `storageBackend`, `graphDatabase`.

Весь блок применения изменений выполняется под write-lock `GraphAccessGuard`, а графовые чтения — под read-lock, поэтому внутри одного JVM читатели не наблюдают частично применённые батчи.

Состояние последней синхронизации (`running` / `success` / `failed`, время начала/окончания, ошибка или результат) доступно в `GET /api/graph/health`. При успешном CRUD события/пользователя фоновая синхронизация запускается автоматически через `GraphAutoSync` с debounce; периодическая синхронизация работает как страховка от пропущенных изменений.

Запуск синхронизации и сверки:

```powershell
# инкрементальная синхронизация вручную (ADMIN, HTTP Basic)
curl.exe -u admin:admin123 -X POST http://localhost:8081/api/graph/sync

# read-only сверка проекции с PostgreSQL/CouchDB без изменения графа
curl.exe -u admin:admin123 http://localhost:8081/api/graph/reconcile
```

Ответ `/sync` содержит поля `status`, `synchronizedAt`, `syncMode=incremental-upsert`, `durationMs`, `sourceUsers`, `sourceEvents`, `sourceActions`, `vertices`, `edges`, `createdVertices`, `updatedVertices`, `deletedVertices`, `createdEdges`, `deletedEdges`, `createdEventRelations`, `storageBackend`, `graphDatabase`.

`GET /api/graph/reconcile` строит ожидаемую модель графа из тех же источников (пользователи PostgreSQL, события и `CREATE`-действия CouchDB) и сравнивает её с фактическим содержимым JanusGraph, не изменяя граф. В ответе возвращаются:

- `status` (`consistent` / `inconsistent`), `consistent`, `checkedAt`;
- `expectedVertices`, `expectedEdges`, `actualVertices`, `actualEdges`;
- `missingVertexCount` / `missingVertices`, `extraVertexCount` / `extraVertices`, `propertyMismatchCount` / `propertyMismatches` (расхождения label или свойств);
- `missingEdgeCount` / `missingEdges`, `extraEdgeCount` / `extraEdges`, `edgeMismatchCount` / `edgeMismatches` (расхождения label или концов ребра).

Списки расхождений в ответе ограничены выборкой до 100 элементов, при этом счётчики отражают полное количество расхождений. Служебные `BenchmarkNode` и `BENCHMARK_LINK` при сверке и расчёте компонент связности игнорируются.

Важно понимать фактическое поведение:

- `/sync` применяет изменения к существующему графу (upsert по `stableId`, удаление сирот) батчами и не делает полный `drop()`;
- `GraphAccessGuard` удерживает write-lock на время применения батчей, а графовые чтения — read-lock, поэтому внутри одного экземпляра читатель видит граф до или после синхронизации, а не промежуточные батчи;
- изменения пользователей/книг запускают отложенную фоновую синхронизацию автоматически; `/api/graph/reconcile` доступен для диагностики расхождений, `/api/graph/sync` — для принудительной синхронизации;
- операции чтения и записи в `GraphQueryService` и `GraphProjectionService` закрывают транзакции JanusGraph через `commit()`/`rollback()`;
- при нескольких экземплярах приложения блокировка и автоматическая синхронизация остаются локальными для каждого экземпляра; для кластерного развёртывания нужны распределённая блокировка/очередь.

## 4. Наследование прав и обходы

Права роли определяются транзитивно: пользователь получает права всех ролей, достижимых по `HAS_ROLE`, затем по `INHERITS_ROLE`, и права, выданные через `GRANTS_PERMISSION`. Например:

- `USER`: `EVENT_READ`;
- `LIBRARIAN`: `EVENT_CREATE`, `EVENT_UPDATE`, `EVENT_READ` (через наследование `USER`);
- `ADMIN`: все 6 прав (через наследование `LIBRARIAN`/`USER` и собственные `EVENT_DELETE`, `USER_MANAGE`, `ROLE_MANAGE`).

Обходы реализованы на Gremlin в `GraphQueryService`:

- **Соседи на глубине 1 и 2** — `neighbors(stableId, depth, direction)`: старт ищется через `g.V().has('stableId', stableId)`, затем выполняется `repeat(step.simplePath()).emit().times(depth).path()`, где `step` зависит от `direction`: `both` (по умолчанию), `out` или `in`. `simplePath()` защищает от циклов, `emit()` выдаёт вершины на каждом шаге, в ответе для каждой вершины остаётся минимальная достижимая глубина (`depth=1|2`). Недопустимое направление даёт 400.
- **Унаследованные права** — `effectivePermissions(userId)`: одним Gremlin-обходом от пользователя `out('HAS_ROLE')` с `union(identity(), repeat(out('INHERITS_ROLE').simplePath()).emit())`, затем `out('GRANTS_PERMISSION').values('code').dedup()`; жёсткого ограничения в 10 шагов нет, циклы исключаются `simplePath()`. Отдельно проверяется наличие роли у пользователя (404, если вершина/роль не найдены).
- **Компоненты связности** — `connectedComponents()`: вершины и рёбра читаются из JanusGraph и копируются в in-memory `TinkerGraph`, после чего запускается `graph.traversal().withComputer().V().connectedComponent()`. Это локальный TinkerGraphComputer, а не распределённый GraphComputer поверх JanusGraph: для учебного графа работает, но требует O(V+E) памяти. Настроен предохранитель `janusgraph.components.max-vertices` (по умолчанию 10 000 доменных вершин): при превышении возвращается HTTP 413 и граф не копируется в память. `BenchmarkNode`/`BENCHMARK_LINK` игнорируются.
- **Профилирование** — `profile(stableId)`: сначала проверяет существование вершины (иначе 404), затем выполняет `g.V(startId).both().fold().profile()` (`.fold()` гарантирует получение метрик даже у вершины без рёбер) и возвращает:
  - `vertexId`, `query`, `index=byStableId`;
  - `durationMs` — общую длительность обхода;
  - `metrics` — текстовое представление `TraversalMetrics`;
  - `steps` — структурированный список шагов `{name, durationMs, counts, annotations, nested}` для анализа использования индекса и стоимости шагов.

## 5. REST API графа

Все endpoints начинаются с `/api/graph`. Для административных операций нужна роль `ADMIN` (HTTP Basic, например `admin:admin123`).

| Метод и URL | Доступ | Назначение |
|---|---|---|
| `GET /api/graph/health` | ADMIN | Доступность JanusGraph/ScyllaDB, последняя ошибка и состояние последней синхронизации |
| `POST /api/graph/sync` | ADMIN | Инкрементальная синхронизация проекции из PostgreSQL/CouchDB (upsert + удаление сирот) |
| `GET /api/graph/reconcile` | ADMIN | Read-only сверка проекции с источниками и отчёт о расхождениях |
| `GET /api/graph/neighbors?vertexId=user:admin&depth=1\|2&direction=both\|out\|in` | ADMIN | Соседи на глубине 1 или 2 с выбором направления рёбер (параметр `vertexId` принимает `stableId`) |
| `GET /api/graph/users/{userId}/permissions` | ADMIN или сам пользователь | Унаследованные права пользователя (список кодов, отсортирован) |
| `GET /api/graph/components` | ADMIN | Компоненты связности через TinkerPop GraphComputer (лимит `JANUSGRAPH_COMPONENTS_MAX_VERTICES`) |
| `GET /api/graph/profile?vertexId=user:admin` | ADMIN | Структурированный `profile()` обхода соседей и проверка использования индекса |
| `POST /api/graph/benchmark/deep?vertices=1000&depth=900&runs=5&warmup=1` | ADMIN | Одиночный замер глубокого обхода разреженного графа (warmup + серия замеров) |
| `POST /api/graph/benchmark/suite?vertices=5000&depths=100,500,1000,2000,3000,4000,5000&runs=50&warmup=5` | ADMIN | Серия глубин на одном временном графе; возвращает `setupMs`, `cleanupMs` и результаты по каждой глубине |
| `GET /api/graph/statistics` | ADMIN | Общее количество и отдельные счётчики доменных/benchmark вершин и рёбер, имена backend/database |

Пример проверки:

```powershell
curl.exe -u admin:admin123 "http://localhost:8081/api/graph/health"
curl.exe -u admin:admin123 -X POST http://localhost:8081/api/graph/sync
curl.exe -u admin:admin123 "http://localhost:8081/api/graph/reconcile"
curl.exe -u admin:admin123 "http://localhost:8081/api/graph/users/admin/permissions"
curl.exe -u admin:admin123 "http://localhost:8081/api/graph/neighbors?vertexId=user:admin&depth=2&direction=out"
curl.exe -u admin:admin123 "http://localhost:8081/api/graph/components"
curl.exe -u admin:admin123 "http://localhost:8081/api/graph/profile?vertexId=user:admin"
curl.exe -u admin:admin123 -X POST "http://localhost:8081/api/graph/benchmark/deep?vertices=1000&depth=900&runs=5&warmup=1"
curl.exe -u admin:admin123 "http://localhost:8081/api/graph/statistics"
```

Ожидаемый результат для демо-данных: `admin` имеет все 6 прав, обычный пользователь — `EVENT_READ`, `/neighbors` возвращает вершины с полями `stableId`, `label`, `name`/`title`/`code`, `depth`.

## 6. Настройки ScyllaDB и согласованности

JanusGraph использует CQL-бэкенд и keyspace `library_graph` в кластере ScyllaDB из лабораторной №3 (RF=3, `datacenter1`). В `docker-compose.yml` для приложения заданы:

- `JANUSGRAPH_REPLICATION_FACTOR=3`;
- `JANUSGRAPH_READ_CONSISTENCY=QUORUM`;
- `JANUSGRAPH_WRITE_CONSISTENCY=QUORUM`;
- `JANUSGRAPH_STORAGE_HOSTNAME=scylla1,scylla2,scylla3`.

Обоснование **QUORUM** при RF=3: запись подтверждается 2 из 3 реплик, чтение — тоже 2 из 3; выполняется `W + R = 4 > 3`, поэтому чтение после успешной записи видит актуальные данные. QUORUM сохраняет доступность при отказе одного узла (что проверялось в лабораторной №3 про hinted handoff), в отличие от `ALL`, который при RF=3 требует все три реплики и при отказе узла теряет доступность. Для производной проекции это разумный компромисс между согласованностью и отказоустойчивостью; при нескольких дата-центрах следовало бы использовать `LOCAL_QUORUM`.

Конфигурация соответствует кластеру ScyllaDB из лабораторной №3:

- в `JanusGraphProvider` используется `NetworkTopologyStrategy` с параметрами `datacenter1:3` (через `storage.cql.replication-strategy-options`), что согласовано с `storage.cql.local-datacenter=datacenter1`;
- в `docker-compose.yml` для `app` перечислены все три контактных узла `JANUSGRAPH_STORAGE_HOSTNAME=scylla1,scylla2,scylla3`;
- `docker-compose.yml` содержит полный набор сервисов (`postgres`, `etcd`, `couchdb1`, `couchdb2`, `scylla1/2/3`, `app`) и volumes; CRUD лабораторных №1–3 и графовый backend поднимаются одной командой `docker compose up -d --build`;
- compatibility JanusGraph 1.2.0 с ScyllaDB 5.4.4 требует проверки запуском (официально заявлена совместимость с более новой версией ScyllaDB).

## 7. Эксперимент с глубоким обходом

Проверка API и графовой части:

```powershell
python graph_api_check.py
```

Скрипт проверяет `/api/graph/health`, существующие API (`/api/events`, `/api/action-history/health`), выполняет `/api/graph/sync` и `/api/graph/reconcile`, проверяет права `admin`, соседей на глубине 1/2, компоненты связности, `profile()` и `statistics()`. По каждому пункту выводится `OK/FAIL`, код возврата `0` — все проверки прошли. При необходимости можно сохранить профиль: `python graph_api_check.py --profile-output profile-user-admin.json`.

Эксперимент с разреженным графом:

```powershell
python graph_deep_experiment.py `
  --vertices 5000 `
  --depths 100,500,1000,2000,3000,4000,5000 `
  --runs 50 `
  --warmup 5
```

Скрипт вызывает `POST /api/graph/benchmark/suite` для каждого размера графа: создаётся один временный граф-цепочка, на нём последовательно измеряются все указанные глубины. Скрипт проверяет ожидаемое количество обработанных вершин/рёбер (`min(depth+1, vertices)` и `min(depth, vertices-1)`), сохраняет `graph-deep-experiment-results.csv` с задержками `min/median/mean/p95/max`, счётчиками обработанных вершин/рёбер, `verticesPerSecond`, `setupMs`, `cleanupMs`, а после прогонов проверяет через `/api/graph/statistics`, что временные benchmark-вершины и рёбра удалены. Для сохранения полных JSON-ответов используется `--json-output graph-deep-experiment-results.json`.

`POST /api/graph/benchmark/suite?vertices=N&depths=D1,D2,...&runs=R&warmup=W`:

1. Ограничивает параметры: `vertices` от 2 до 20 000, глубина от 1 до 10 000, `runs` от 1 до 100, `warmup` от 0 до 50. Для одиночного `/benchmark/deep` ограничения аналогичные по вершинам/глубине.
2. Создаёт в транзакции `N` вершин `BenchmarkNode` и цепочку из `N-1` рёбер `BENCHMARK_LINK` (разреженный граф степени ~2 с уникальным `runId`) один раз на весь набор глубин, фиксирует транзакцию и отдельно измеряет `setupMs`.
3. Для каждой глубины выполняет `W` прогревочных обходов (не учитываются), затем `R` замеров Gremlin-обхода `repeat(outE('BENCHMARK_LINK').sideEffect(...).inV().sideEffect(...)).emit().times(depth)` без материализации `.path()`; счётчики вершин/рёбер — лёгкие инкременты, после каждого замера транзакция закрывается, чтобы не смешивать кэш.
4. Возвращает `createdVertices`, `createdEdges`, `warmupRuns`, `measuredRuns`, `setupMs`, `cleanupMs` и список `results` по глубинам с полями `depth`, `processedVertices`, `processedEdges`, `minMs`, `medianMs`, `meanMs`, `p95Ms`, `maxMs`, `verticesPerSecond`.
5. После всех глубин удаляет вершины с `benchmarkRunId=runId` через индекс `byBenchmarkRunId`, делает `commit()` и отдельно измеряет `cleanupMs`.

`POST /api/graph/benchmark/deep?vertices=N&depth=D&runs=R&warmup=W` оставлен для одиночного замера: он создаёт цепочку, выполняет `W` прогревочных и `R` измеряемых обходов, возвращает `elapsedMs` (равен `medianMs`), `minMs`, `medianMs`, `meanMs`, `p95Ms`, `maxMs`, `processedVertices`, `processedEdges`, `verticesPerSecond`, после чего удаляет временные элементы.

Что важно для корректной интерпретации результатов:

- `processedVertices`/`processedEdges` — число элементов, пройденных обходом (для цепочки без ветвлений совпадает с числом уникальных вершин/рёбер);
- временные `BenchmarkNode` находятся в том же графе, что и проекция, но игнорируются в `/reconcile` и `/components`; на время эксперимента они могут попадать в общий `/statistics`;
- при глубине больше длины цепочки обход естественно остановится на последней вершине;
- `setupMs`/`cleanupMs` показывают стоимость создания/удаления временного графа и не входят в задержку обхода;
- для воспроизводимого отчёта фиксируйте параметры `vertices/depths/runs/warmup` и полученные `medianMs`/`p95Ms`/`processedVertices`/`processedEdges`.

## 8. Ограничения и что стоит доработать

- **Многопоточность/несколько инстансов**: `GraphAccessGuard` и `synchronized` действуют внутри одного JVM; при нескольких экземплярах приложения нужна распределённая блокировка или очередь.
- **GraphComputer**: компоненты связности считаются на локальной копии в TinkerGraph; для больших графов это не OLAP поверх JanusGraph, а копирование всего графа в heap. Размер ограничен параметром `janusgraph.components.max-vertices` (по умолчанию 10 000 вершин, сверх лимита — HTTP 413); для больших графов нужен распределённый GraphComputer-провайдер.
- **Индексы и схема**: есть уникальный индекс `byStableId` (вершины), индекс `byEdgeStableId` (рёбра, без unique — JanusGraph поддерживает unique только для вершин) и `byBenchmarkRunId`; при старте индексы автоматически доводятся до `ENABLED`. Строгие property/label constraints и mixed-индекс пока не заданы — при необходимости их можно добавить для расширенных запросов.
- **Профилирование**: `profile()` возвращает структурированные шаги и проверяет существование вершины; реальные результаты исследования (вывод `profile()` на стенде) фиксируются в отчёте после запуска кластера.
- **Эксперимент**: `/benchmark/suite` создаёт один временный граф на все глубины и возвращает `setupMs`/`cleanupMs` отдельно от `min/median/mean/p95/max`; измеренные значения на стенде внесены в раздел 9.

## 9. Проведённый эксперимент по эффективности

**Дата:** 17.12.2026.

**Стенд:**
- приложение в Docker Compose, HTTP `http://localhost:8081`;
- ScyllaDB 5.4.4, 3 узла, RF=3, `datacenter1`;
- JanusGraph 1.2.0, keyspace `library_graph`, `QUORUM` на чтение/запись;
- включён `cache.db-cache=true` (TTL 60 с).

**Как проводился эксперимент:**

```powershell
python graph_deep_experiment.py `
  --vertices 5000 `
  --depths 100,500,1000,2000,3000,4000,5000 `
  --runs 50 `
  --warmup 5 `
  --output graph-deep-experiment-results.csv `
  --json-output graph-deep-experiment-results.json
```

1. Скрипт проверил доступность графа через `/api/graph/health`.
2. Для `vertices=5000` выполнен один вызов `POST /api/graph/benchmark/suite?vertices=5000&depths=100,500,1000,2000,3000,4000,5000&runs=50&warmup=5`: сервер один раз создал разреженный граф-цепочку из 5000 вершин `BenchmarkNode` и 4999 рёбер `BENCHMARK_LINK` (степень вершин ≈2) с уникальным `runId`. Создание графа заняло `setupMs ≈ 5 976 мс`, удаление — `cleanupMs ≈ 24 694 мс`; эти величины измеряются отдельно и не входят в задержку обхода.
3. Для каждой глубины выполнялись 5 прогревочных и 50 измеряемых обходов Gremlin:
   `repeat(outE('BENCHMARK_LINK').sideEffect(...).inV().sideEffect(...)).emit().times(depth)`.
   Счётчики обработанных вершин/рёбер в `sideEffect` выполнены лёгкими инкрементами, чтобы уменьшить GC-шум; после каждого замера транзакция закрывалась, чтобы не смешивать кэш транзакций. На глубине 5000 обход достигает конца цепочки (4999 рёбер), поэтому обрабатывается 5000 вершин и 4999 рёбер.
4. В каждом измеряемом прогоне фиксировались задержка обхода (`min/median/mean/p95/max`) и число обработанных вершин/рёбер; для всей серии HTTP wall time составил ≈41 253 мс.
5. Скрипт проверил ожидаемые значения для цепочки:
   - вершины `min(depth + 1, vertices)`;
   - рёбра `min(depth, vertices - 1)`.
6. После эксперимента проверены `/api/graph/statistics` (`benchmarkVertices=0`, `benchmarkEdges=0`) и `/api/graph/reconcile` (`consistent=true`).

**Результаты (N=5000, 50 измеряемых прогонов, 5 warmup):**

| Глубина | Обработано вершин | Обработано рёбер | Min, мс | Медиана, мс | Среднее, мс | P95, мс | Max, мс | Вершин/с (по медиане) |
|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| 100 | 101 | 100 | 1.104 | 2.047 | 2.864 | 6.022 | 15.271 | 49 341 |
| 500 | 501 | 500 | 2.899 | 3.629 | 4.329 | 7.153 | 13.030 | 138 065 |
| 1000 | 1001 | 1000 | 5.967 | 7.928 | 8.406 | 13.109 | 15.401 | 126 265 |
| 2000 | 2001 | 2000 | 10.947 | 13.577 | 13.430 | 16.332 | 17.200 | 147 383 |
| 3000 | 3001 | 3000 | 17.380 | 19.034 | 19.928 | 24.565 | 28.229 | 157 667 |
| 4000 | 4001 | 4000 | 22.568 | 26.367 | 27.602 | 33.137 | 37.615 | 151 744 |
| 5000 | 5000 | 4999 | 29.508 | 34.730 | 40.986 | 76.721 | 91.905 | 143 968 |

![График результатов эксперимента: задержка глубокого обхода и обработанные вершины/рёбра](graph-deep-experiment-plot.png)

График построен скриптом:

```powershell
python plot_graph_experiment.py --input graph-deep-experiment-results.csv --output graph-deep-experiment-plot.png
```

**Выводы и наблюдения:**
- Количество обработанных вершин/рёбер строго соответствует длине цепочки: 101/100 на глубине 100, 1001/1000 на глубине 1000, 3001/3000 на глубине 3000, 4001/4000 на глубине 4000, и на глубине 5000 обход упирается в конец цепочки — 5000 вершин и 4999 рёбер.
- При одном временном графе на всю серию и лёгких счётчиках задержка растёт монотонно с глубиной: медиана 2.0 → 3.6 → 7.9 → 13.6 → 19.0 → 26.4 → 34.7 мс, p95 6.0 → 7.2 → 13.1 → 16.3 → 24.6 → 33.1 → 76.7 мс. На глубине 5000 заметен более высокий разброс (max 91.9 мс), что ожидаемо для самой длинной серии.
- Создание и удаление временного графа (`setupMs` + `cleanupMs` ≈ 30.7 с) доминируют в общем HTTP wall time ≈ 41.3 с и в latency обхода не включены.
- Измеряется latency одного последовательного обхода после warmup при включённом кэше JanusGraph (hot-cache); это не конкурентный нагрузочный тест и не cold-cache замер из ScyllaDB. Время `commit()` также не входит в замер обхода.
