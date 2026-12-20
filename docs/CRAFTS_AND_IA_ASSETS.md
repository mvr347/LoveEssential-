# Крафты, рецепты и картинки ItemsAdder (2026-12-11)

Составлено по реальному коду и конфигам веток `claude/kind-gauss-9hj2bi`, а не по плану.

**Принцип:** у каждого предмета есть ключ `itemsadder-id` в конфиге. Пустой ключ — ванильный материал с меткой PDC, всё работает без картинок.
Текстуры предметов — PNG 16x16. Ресурспак рисуете вы, плагины только ссылаются на id.

## 1. Что нарисовать (ItemsAdder)

| Предмет | Ключ конфига | Рекомендуемый id | Что нарисовать | Без картинки |
|---|---|---|---|---|
| Билет путника | LoveEssential `waystones.traveler-ticket.itemsadder-id` | `voidcore:stranger_ticket` | бумажный билет с печатью | PAPER |
| Свиток телепортации | LoveTweaks `teleport-scroll.item.itemsadder-item` | `voidcore:teleport_scroll` | свиток | PAPER |
| Свиток по координатам | LoveTweaks `…coordinate…itemsadder-item` (сейчас `voidcore:coord_teleport_scroll`) | `voidcore:coord_teleport_scroll` | свиток с компасной печатью | PAPER |
| Зелье очищения | LoveTweaks `purification…itemsadder-item` (пусто) | `voidcore:purification_potion` | флакон | ванильное зелье |
| Зелье адаптации I | LoveBrew `recipes.yml` `itemsadder_id` (уже стоит) | `voidcore:adaptation_posion` | флакон | ванильное зелье |
| Усиленное зелье адаптации II | LoveBrew `recipes.yml` (уже стоит) | `voidcore:adaptation_posion_2` | тот же флакон, ярче | ванильное зелье |
| Свитки рецептов по ступеням | LoveBrew `itemsadder.recipe_scroll_basic / _good / _secret` (пусто = общий `lovebrew:recipe_scroll`) | `voidcore:basic_recipe`, `voidcore:good_recipe`, `voidcore:secret_recipe` | три цвета печати | общий свиток |
| Эмблема гильдии (бывший Гильдейский щит) | LoveClans `diplomacy.guild-shield.itemsadder-id` | `voidcore:guild_shield_emblem` | щит с гербом | SHIELD |
| Знамя переноса столицы (бывшая печать) | LoveClans `clans.capital.relocation-seal.itemsadder-id` | `voidcore:transport_flag` | сургучная печать | PAPER |
| Метеоритный компас (предмет) | LoveEssential `calamities.events` `meteor-compass.itemsadder-id` | `voidcore:meteor_compass` | компас с голубым кристаллом и рунами | COMPASS с меткой PDC |
| Горячий метеорит (блок) | LoveEssential `calamities.events` `hot-itemsadder-id` | `voidcore:meteor_hot` | тёмный камень с раскалёнными жилами | MAGMA_BLOCK |
| Остывший метеорит (блок) | `cooled-itemsadder-id` | `voidcore:meteor_cooled` | тёмный камень с остывшими прожилками | OBSIDIAN |
| Дно трещины (блок) | `floor-itemsadder-id` | `voidcore:rift_floor` | чёрная порода с красным свечением | ванильный блок |
| Запечатанная трещина (блок) | `sealed-itemsadder-id` | `voidcore:rift_sealed` | обсидиан с трещинами | ванильный блок |

Блоки ItemsAdder подключены рефлексией и на живом сервере не проверены (см. чек-лист в `docs/METEORS_RIFTS.md`).

**Не требуют картинок ItemsAdder:** баннер «свободное место» в рейтинге кланов (ванильный белый баннер с восемью слоями), головы кнопок меню (хеши текстур), Полевой Бестиарий (ванильная книга; необязательная иконка не подключена), гемы LoveClaims (создаются их `GemFactory`), скины Возничего и метеоролога (задаются через `/npc`).

## 2. Крафты и рецепты

### Варка LoveBrew (новые рецепты, `recipes.yml`, в конце файла)

| Рецепт | Тип / ступень | Мин. уровень | Цена | Ингредиенты |
|---|---|---|---|---|
| `adaptation_elixir` Зелье адаптации | special / good | 1 | 140 | светящиеся ягоды x2, аметистовый осколок x1, ламинария x1 |
| `adaptation_elixir_ii` Усиленное зелье адаптации | special / secret | 1 | 420 | жемчуг Края x1, светящаяся пыль x2, аметистовый осколок x1 |
| `honey_beer` Медовое пиво | beer / basic | 1 | 40 | пшеница x4, медовая бутылка x2, семена пшеницы x1 |
| `melon_cider` Арбузный сидр | cider / basic | 1 | 38 | ломтик арбуза x6, сахар x2, яблоко x1 |
| `pumpkin_ale` Тыквенный эль | beer / good | 2 | 70 | пшеница x4, тыква x2, какао-бобы x1, сахар x1 |
| `spiced_cider` Пряный сидр | cider / good | 3 | 75 | яблоко x4, медовая бутылка x1, какао-бобы x1, сахар x1 |

- Зелье адаптации I: 4★ даёт 60 с, 5★ даёт 90 с. Зелье II: 4★ даёт 120 с, 5★ даёт 180 с (`adaptation.duration-by-stars` в LoveBrew).
- **Рецепт II открывается сам**, когда игрок сварил идеальное (5★) зелье адаптации I.
- Рецепт «подъёма» `revive_elixir` (золотое яблоко, соты x2, светящаяся пыль x2) остался прежним. Его, как и `adaptation_elixir`, открывают особые квесты трактирщика.
- Рецепты на живом сервере не обновятся сами: `recipes.yml` из папки данных нужно дополнить вручную.

### Не крафтятся, а продаются или выпадают (так задумано)

- **Билет путника, свиток телепортации, свиток по координатам**: лавка Возничего (`carriage.shop.ticket-price` 1g, `teleport-scroll-price` 12i, `coordinate-scroll-price` 8i; цены назначил владелец 2026-12-11). Билет также лежит в потерянных грузах.
- **Гильдейский щит и печать переноса столицы**: Гильдмастер (`clans.guildmaster.prices.shield` 5g, `relocation` 1g, признание 3g; цены выставил владелец).
- **Незеритовый слиток из обломков метеоритов**: ванильный крафт (4 обломка + 4 золота), новых нет.

## 3. Награды квестами и лут

- Квесты `personal_innkeeper_revive` и `personal_innkeeper_adaptation` открывают рецепты `revive_elixir` и `adaptation_elixir`. Квест `personal_hunter_bestiary` выдаёт Полевой Бестиарий (15 зомби, 10 скелетов).
- Базовые гемы за квесты: `personal_hunter_wolf` даёт vita x1, `personal_innkeeper_cask` даёт ceres x1, `personal_craftsman_anvil` даёт domain x1, `personal_herald_letter` даёт demos x1.
- Потерянные грузы: алмазы урезаны до редкой строки 1-3. Новые редкие записи: зелья адаптации, пряный сидр, тыквенный эль, очищение, билет, свитки рецептов.

## 4. Найдено при сборке этого документа

- LoveTweaks: в конфиге свитка телепортации `itemsadder-item: 'voidcore'` — это только пространство имён, а не id предмета. Скорее всего это ошибка настройки, и ключ нужно заменить на `voidcore:teleport_scroll` либо очистить.

## Файлы текстур, названные владельцем (2026-12-12)

| Файл | IA-id | Предмет |
|---|---|---|
| `adaptation_posion.png` | `voidcore:adaptation_posion` | Зелье адаптации I |
| `adaptation_posion_2.png` | `voidcore:adaptation_posion_2` | Усиленное зелье адаптации II |
| `revive_poison.png` | `voidcore:revive_poison` | Эликсир подъёма |
| `basic_recipe.png` / `good_recipe.png` / `secret_recipe.png` | `voidcore:basic_recipe` / `good_recipe` / `secret_recipe` | Свитки рецептов по ступеням |
| `stranger_ticket.png` | `voidcore:stranger_ticket` | Билет путника |
| `guild_shield_emblem.png` | `voidcore:guild_shield_emblem` | Эмблема гильдии |
| `transport_flag.png` | `voidcore:transport_flag` | Знамя переноса столицы (материал IA-предмета НЕ баннер: его можно поставить блоком) |

Пространство имён `voidcore` — допущение (владелец назвал только файлы). Значения в уже лежащих на сервере `config.yml` не меняются сами: проставить вручную.
