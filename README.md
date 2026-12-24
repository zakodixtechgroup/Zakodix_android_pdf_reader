# Zakodix PDF Lite

**Лёгкий и быстрый просмотрщик PDF для Android.** Одна задача — открыть и удобно прочитать PDF-файл.
Без рекламы, без доступа в интернет, без сторонних библиотек и лишних разрешений. Release APK ≈ 36 КБ.

<p>
  <b>Разработчик:</b> <a href="https://zakodix.tech/">Zakodix Tech Group</a><br>
  <b>Репозиторий:</b> <a href="https://github.com/zakodixtechgroup/Zakodix_android_pdf_reader">github.com/zakodixtechgroup/Zakodix_android_pdf_reader</a><br>
  <b>Текущая версия:</b> 1.0.0 (versionCode 10000)<br>
  <b>Лицензия:</b> <a href="LICENSE">MIT</a>
</p>

<p align="center">
  <img src="docs/screenshots/empty.png" width="250" alt="Zakodix PDF Lite — стартовый экран">
  &nbsp;&nbsp;
  <img src="docs/screenshots/reading.png" width="250" alt="Zakodix PDF Lite — просмотр PDF">
  &nbsp;&nbsp;
  <img src="docs/screenshots/about.png" width="250" alt="Zakodix PDF Lite — о приложении">
</p>

## Возможности

- Открытие PDF из файлового менеджера, браузера, мессенджеров: «Открыть с помощью» и «Поделиться».
- Выбор файла внутри приложения через системный диалог документов.
- Плавная вертикальная прокрутка всех страниц с инерцией (fling).
- Масштабирование жестом (pinch-to-zoom) и двойным тапом (2.5× / сброс к ширине экрана).
- Панорамирование увеличенной страницы, прокрутка колесом мыши (Samsung DeX).
- Номер текущей страницы; верхняя панель скрывается тапом по документу.
- «Недавний файл» на стартовом экране — сохраняется только для файлов с постоянным разрешением на чтение.
- Экран «О приложении»: версия, разработчик и ссылка на сайт.
- Тёмный интерфейс, русская и английская локализация.
- Адаптивная иконка с monochrome-слоем для тематических иконок One UI.

## Безопасность и разрешения

Приложение не запрашивает **ни одного разрешения Android** (в APK нет ни одной записи `uses-permission`).

- **Нет доступа в интернет.** Разрешение `INTERNET` не объявлено, поэтому ОС блокирует создание сетевых сокетов. В коде нет сетевых библиотек, WebView и сторонних runtime-зависимостей; очистка трафика запрещена (`usesCleartextTraffic="false"`).
- **Нет доступа к памяти, фото, контактам и т.п.** PDF читается только по разрешению на конкретный файл: его выдаёт системный диалог выбора файла (`ACTION_OPEN_DOCUMENT`) или другое приложение через «Открыть с помощью» / «Поделиться» (`ACTION_VIEW` / `ACTION_SEND`). Разрешение всегда только на чтение.
- **Ссылка на сайт** `https://zakodix.tech/` на экране «О приложении» открывается только по нажатию пользователя и передаётся внешнему браузеру; само приложение в сеть не обращается.
- **Резервное копирование отключено:** `allowBackup="false"`, `fullBackupContent="false"` и правила `dataExtractionRules` исключают облачную копию и перенос на другое устройство.
- Принимаются только локальные URI (`content://` и `file://`), сетевые схемы отклоняются.
- Защита от вредоносного или бесконечного потока данных: копирование в кэш ограничено 512 МБ, число страниц — 20 000.
- Release-сборка проходит R8 + сокращение ресурсов и подписывается ключом с `CN=Zakodix Tech Group` (APK Signature Scheme v2). Keystore и `keystore.properties` в репозиторий не входят.

## Ограничения

- PDF с паролем не открываются: системный `PdfRenderer` не поддерживает зашифрованные файлы. Приложение показывает понятное сообщение об ошибке.
- Поиска по тексту, закладок и аннотаций нет — приложение решает только одну задачу: просмотр.
- Минимальная версия Android — 8.0 (API 26), целевая — Android 17 (API 37).

## Установка на телефон

1. Скачайте APK из раздела [Releases](https://github.com/zakodixtechgroup/Zakodix_android_pdf_reader/releases) (или соберите сами).
2. Скопируйте файл на телефон и откройте его, разрешив установку из этого источника.
3. На Samsung с One UI может быть включён **Auto Blocker**: `Настройки → Безопасность и конфиденциальность → Auto Blocker` — его нужно временно выключить.
4. После установки откройте любой PDF и выберите **Zakodix PDF Lite → Всегда**, чтобы назначить приложение обработчиком PDF по умолчанию.

## Сборка

### Требования

- JDK 17+ (проверено на JDK 23);
- Android SDK Platform 37.0 (Android 17), Build-Tools 37.0.0, Platform-Tools;
- Gradle Wrapper входит в репозиторий (Gradle 9.9.4, AGP 9.5.3).

### Команды

```powershell
$env:JAVA_HOME='C:\path\to\jdk'
$env:ANDROID_HOME='C:\path\to\android-sdk'
$env:GRADLE_USER_HOME='D:\path\to\gradle-home'   # необязательно
.\gradlew.bat assembleRelease
```

Готовый APK: `app\build\outputs\apk\release\Zakodix-PDF-Lite-v1.0.0.apk`.
Задача `assembleRelease` также автоматически копирует его в `dist\Zakodix-PDF-Lite-v1.0.0.apk`.

Другие полезные задачи:

```powershell
.\gradlew.bat assembleDebug     # отладочная сборка
.\gradlew.bat lintRelease       # статический анализ
.\gradlew.bat installRelease    # установка на подключённое устройство
```

### Подпись release-сборки

Ключ подписи и `keystore.properties` в репозиторий не входят (они в `.gitignore`).
Локально создайте `keystore.properties` по образцу `keystore.properties.example` и укажите свой keystore.
Если `keystore.properties` отсутствует, release-сборка подписывается отладочным ключом — такой APK можно установить для проверки, но он не подходит для публикации обновлений.

## Версионность и релизы

Единственный источник версии — файл [`version.properties`](version.properties):

```properties
VERSION_NAME=1.0.0
```

`versionName` берётся из `VERSION_NAME`, а `versionCode` вычисляется автоматически:
`major × 10000 + minor × 100 + patch` (например, `1.0.0` → `10000`, `1.0.1` → `10001`, `1.1.0` → `10100`).
Схема соответствует [Semantic Versioning](https://semver.org/lang/ru/).

Имена собранных APK тоже привязаны к версии:
`app\build\outputs\apk\release\Zakodix-PDF-Lite-v<версия>.apk` (и копия в `dist\`) для release,
`app\build\outputs\apk\debug\Zakodix-PDF-Lite-v<версия>-debug.apk` для debug.

### Как выпустить новую версию

1. Обновите `VERSION_NAME` в `version.properties` (например, `1.0.1`).
2. Опишите изменения в [`CHANGELOG.md`](CHANGELOG.md).
3. Закоммитьте изменения и поставьте тег:
   ```bash
   git add -A
   git commit -m "release: v1.0.1"
   git tag -a v1.0.1 -m "Zakodix PDF Lite 1.0.1"
   git push origin main --tags
   ```
4. Соберите `Zakodix-PDF-Lite-v1.0.1.apk` (появится в `app\build\outputs\apk\release\` и в `dist\`) и прикрепите его к GitHub Release для тега `v1.0.1`.

История версий: [`CHANGELOG.md`](CHANGELOG.md).

## Структура проекта

```
app/
  src/main/java/tech/zakodix/pdfreader/
    MainActivity.java   — интерфейс, интенты, выбор файла, экран «О приложении»
    PdfView.java        — движок просмотра на PdfRenderer: вёрстка страниц, зум, жесты, кэш bitmap
  src/main/res/         — layout, строки (en / ru), темы, иконки
  build.gradle.kts      — конфигурация модуля, версия из version.properties, подпись
version.properties      — единственный источник версии (SemVer)
CHANGELOG.md            — история изменений
keystore.properties.example — шаблон для локальной подписи
```

## Разработчик

**Zakodix Tech Group** — [https://zakodix.tech/](https://zakodix.tech/)

© 2026 Zakodix Tech Group. Код распространяется по лицензии [MIT](LICENSE).
