![Скачиваний этой версии](https://img.shields.io/github/downloads/oruviyex18/AndMTProto/android-v{{VERSION}}/total?label=%D0%A1%D0%BA%D0%B0%D1%87%D0%B8%D0%B2%D0%B0%D0%BD%D0%B8%D0%B9)

{{SUMMARY}} Ядро прокси — неизменённый [tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) **{{CORE_VERSION}}**.

## Что нового

{{CHANGES}}

## Что это

AndMTProto запускает на телефоне локальный MTProto-прокси (`127.0.0.1`) для приложения Telegram. Прокси передаёт трафик Telegram через WebSocket-соединения с серверами Telegram, а если они недоступны — через Cloudflare. Внешние серверы не нужны, данные передаются в том же зашифрованном виде. Прокси работает только для Telegram на этом же телефоне.

## Установка

**Требования:** Android 7.0 или новее, 64-битный процессор (ARM64 или x86_64), установленное приложение Telegram.

1. Скачайте `AndMTProto-android-v{{VERSION}}.apk` из раздела **Assets** ниже.
2. Откройте файл. Если Android спросит, разрешите установку приложений из этого источника (браузера или файлового менеджера) и вернитесь назад.
3. Нажмите **Установить**.

AndMTProto прошёл проверку Google Play Защиты. Если Android всё же предупредит, что приложение установлено не из Google Play, нажмите **Подробнее** → **Всё равно установить**.

`AndMTProto-root-android-v{{VERSION}}.zip` — не приложение, а необязательный модуль Magisk для телефонов с root: он помогает AndMTProto подключаться к CF-прокси по TLS там, где провайдер это блокирует. Без root он не нужен. Подробнее: [режим root](https://github.com/oruviyex18/AndMTProto/blob/main/android/docs/root-mode-ru.md).

**Обновление:** раз в день AndMTProto сам проверяет, вышла ли новая версия, и показывает уведомление (отключается в настройках); то же делает кнопка **Обновить программу** внизу главного экрана. Кнопка **Скачать** в карточке о новой версии открывает APK в браузере — откройте скачанный файл и нажмите «Обновить».
- **Автоматически через [Obtainium](https://github.com/ImranR98/Obtainium)** — открытое приложение, которое следит за релизами на GitHub: [добавить AndMTProto в Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22io.github.oruviyex18.andmtproto%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Foruviyex18%2FAndMTProto%22%2C%22author%22%3A%22oruviyex18%22%2C%22name%22%3A%22AndMTProto%22%2C%22additionalSettings%22%3A%22%7B%5C%22versionExtractionRegEx%5C%22%3A%5C%22%5C%5C%5C%5Cd%2B%5C%5C%5C%5C.%5C%5C%5C%5Cd%2B%5C%5C%5C%5C.%5C%5C%5C%5Cd%2B-android%5C%5C%5C%5C.%5C%5C%5C%5Cd%2B%5C%22%2C%5C%22matchGroupToUse%5C%22%3A%5C%22%5C%22%7D%22%7D).
- **С версии 1.11.2-android.2 или новее** — установите поверх, настройки сохранятся.
- **С версии 1.11.2-android.1 или собранной самостоятельно debug-версии** — сначала удалите старую версию (она подписана другим ключом), затем установите новую. Настройки придётся задать заново.

## Настройка

### 1. Запуск прокси
1. Откройте AndMTProto и нажмите большую кнопку запуска.
2. На Android 13 и новее разрешите уведомления: в уведомлении видно, что прокси работает, и есть кнопки «Остановить» и «Открыть в Telegram». Прокси работает и без разрешения.
3. Под кнопкой должно появиться **«Прокси работает»**.

### 2. Подключение Telegram
**Автоматически:** нажмите **Открыть в Telegram**, затем в Telegram — **Подключить прокси**. Кнопка «Проверить» в том же окне покажет пинг.

**Если Telegram не открылся:** нажмите **Копировать ссылку**, отправьте её себе в «Избранное» в Telegram и нажмите на неё.

**Вручную:** Telegram → **Настройки** → **Данные и память** → **Настройки прокси** → **Добавить прокси** → **MTProto**:
- **Сервер:** `127.0.0.1`
- **Порт:** `1443` (или ваш порт из настроек AndMTProto)
- **Ключ:** `dd` + секрет из настроек AndMTProto (проще скопировать ссылку)

Когда в заголовке Telegram вместо «Соединение…» снова появится «Telegram», всё работает.

### 3. Работа в фоне
Чтобы система не останавливала прокси, пройдите шаги карточки **«Настройте телефон для работы в фоне»** на главном экране. Кнопка шага открывает нужный экран настроек; когда вы вернётесь в AndMTProto, выполненный шаг отметится сам. Когда всё готово, карточка исчезнет.
- **Работа в фоне** — отключите для AndMTProto оптимизацию батареи (названия пунктов зависят от телефона). На Xiaomi, Redmi, POCO: AndMTProto → «Контроль фоновой активности» → «Нет ограничений».
- **Автозапуск** — на Xiaomi, Huawei, Honor, OPPO / realme / OnePlus и Vivo включите автозапуск для AndMTProto. Где приложение не может проверить это само, нажмите «Готово».
- **Запуск при включении** — прокси запустится сам после перезагрузки (после первой разблокировки). Включено по умолчанию.
- **Уведомления** — в уведомлении видно, что прокси работает, и через него приходят новости о новых версиях.
- По желанию добавьте плитку **AndMTProto** в шторку быстрых настроек (карандаш «Изменить» в шторке) — ею можно включать и выключать прокси.

> ⚠️ Пока Telegram настроен на этот прокси, он работает только при запущенном AndMTProto. Если вы выключили прокси, отключите его и в Telegram: **Данные и память** → **Настройки прокси**.

### 4. Если что-то не работает
- **«Порт … уже занят другим приложением»** — на телефоне уже работает другой прокси на этом порту (при первом запуске после установки AndMTProto сам выбирает свободный порт). Нажмите **Использовать порт N**, затем снова **Открыть в Telegram** и **Подключить прокси** (порт изменился).
- **Не загружаются фото и видео** — в **Настройках** в поле **DC → IP** оставьте только `4:149.154.167.220` или очистите его и вернитесь на главный экран — настройки сохранятся. Обычно это нужно на аккаунтах без Premium.
- **Медиа или некоторые каналы грузятся медленно** — общий CF-прокси перегружен. Настройте свой бесплатный Cloudflare Worker или домен: кнопки **Инструкция CF Worker** и **Инструкция для домена CF** в настройках.
- **Нужны подробности** — в **Настройках** откройте **Дополнительно** и включите **Подробный лог**, вернитесь на главный экран и нажмите **Лог** вверху.

## Известные проблемы
- Дата-центры 1, 3 и 5 могут не отвечать через общий CF-прокси; помогает свой CF Worker или домен (ссылки на инструкции — в настройках).

SHA-256 сертификата подписи: `14:03:0C:3F:EE:D9:4B:9F:5F:21:CF:6A:F9:06:B2:F7:C2:8F:54:BD:05:5D:08:67:B5:88:06:49:D3:70:50:7B`. Контрольная сумма APK — в файле `SHA256SUMS` в разделе **Assets**. Скачивайте AndMTProto только отсюда: репозитории с похожими названиями вроде «TG WS Proxy — фикс Telegram» к проекту не относятся.

**Все изменения:** https://github.com/oruviyex18/AndMTProto/compare/android-v{{PREVIOUS}}...android-v{{VERSION}}

<details>
<summary>English</summary>

{{SUMMARY_EN}} Proxy core: unmodified [tg-ws-proxy](https://github.com/Flowseal/tg-ws-proxy) **{{CORE_VERSION}}**.

**What's new:**

{{CHANGES_EN}}

**Install:** Android 7.0+, 64-bit ARM or x86_64. The app has passed Google Play Protect's review; if Android still warns it isn't from Google Play, tap **More details** → **Install anyway**. The app checks for a new version once a day and shows a notification (can be turned off in the settings); so does **Update the app** at the bottom of the main screen. **Download** on the new-version card opens the APK in the browser; open the downloaded file and tap "Update". For automatic updates, add AndMTProto to [Obtainium](https://apps.obtainium.imranr.dev/redirect?r=obtainium://app/%7B%22id%22%3A%22io.github.oruviyex18.andmtproto%22%2C%22url%22%3A%22https%3A%2F%2Fgithub.com%2Foruviyex18%2FAndMTProto%22%2C%22author%22%3A%22oruviyex18%22%2C%22name%22%3A%22AndMTProto%22%2C%22additionalSettings%22%3A%22%7B%5C%22versionExtractionRegEx%5C%22%3A%5C%22%5C%5C%5C%5Cd%2B%5C%5C%5C%5C.%5C%5C%5C%5Cd%2B%5C%5C%5C%5C.%5C%5C%5C%5Cd%2B-android%5C%5C%5C%5C.%5C%5C%5C%5Cd%2B%5C%22%2C%5C%22matchGroupToUse%5C%22%3A%5C%22%5C%22%7D%22%7D). From 1.11.2-android.2 or newer, install over it (settings are kept). The APK's checksum is in `SHA256SUMS` under **Assets**; download it only from here, as look-alike "TG WS Proxy fix" repositories aren't part of the project. From 1.11.2-android.1 or a self-built debug APK, uninstall first (different signing key). `AndMTProto-root-android-v{{VERSION}}.zip` isn't the app: it's an optional Magisk module for rooted phones that lets AndMTProto reach the CF proxy over TLS where the provider blocks it ([root mode](https://github.com/oruviyex18/AndMTProto/blob/main/android/docs/root-mode-en.md)).

**Set up:** tap the big start button, then **Open in Telegram** → **Connect proxy**. Manually: Telegram → Settings → Data and Storage → Proxy Settings → Add Proxy → MTProto, server `127.0.0.1`, port `1443`, key from **Copy link**. Then follow the **Set up the phone for background work** card on the main screen: each step's button opens the right settings screen and the step ticks itself when you come back (battery optimisation off; on Xiaomi background activity control → No restrictions; Autostart on Xiaomi, Huawei, Honor, OPPO/realme/OnePlus and Vivo; Start on boot, on by default; notifications). Optional: the Quick Settings tile.

**Known issues:** DC 1, 3 and 5 may time out through the shared CF proxy; your own CF Worker or domain fixes this.

</details>
