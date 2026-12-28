# Локальные уточнения 0.2

`src/fastcmd.rs` — точный срез [jarvis/core/src/fastcmd.rs](../../jarvis/core/src/fastcmd.rs) из commit 6e88ee9b94fb67c7fd56aec41370858a7e18f014, MIT © 2026 newfpv. Строки не изменены. Сверка из `android`:

```sh
git show 6e88ee9b94fb67c7fd56aec41370858a7e18f014:jarvis/core/src/fastcmd.rs |
  sed -n '4,7p;9,15p;20p;45p;47p;50,57p;63,117p;144,166p;168,173p;406,408p' |
  cmp - core/src/fastcmd.rs
```

Сохранены clarification, классификация времени, нормализация, удаление обращения, зависимые regex и вопросы. Нет Engine, исполнения команд, контекста диалога, wake_profiles и музыки. `None` означает отсутствие уточнения, в том числе для полной команды. Позже срез стоит вынести в отдельный crate upstream, реэкспортировать API в fastcmd, прогнать тесты core и заменить срез зависимостью на согласованный commit.

Единственная зависимость — regex-lite 0.1.9 под MIT. Версия и SHA-256 закреплены в `Cargo.lock` и совпадают с `jarvis/Cargo.lock`. MIT-тексты YaJarvis и regex-lite лежат в `app/src/main/assets` и попадают в APK.

## Сборка

`build-native` собирает host-библиотеку для JNI-тестов и `target/jni/arm64-v8a/liblocal_command.so` для APK. Gradle вызывает его задачей `:native-integration:buildNative` перед тестами и сборкой app. Нужны:

- Rust 1.100.1 с target `aarch64-linux-android`. `build-native` сравнивает `release` из `${RUSTC:-rustc} -vV` с `channel` в `rust-toolchain.toml` и останавливается при расхождении. Проверенный путь — `RUSTC` с официальным rustc 1.100.1 с std для хоста и Android; rustc из Homebrew той же версии проходит проверку версии, но не принимает официальный Android std (E0514). Путь через rustup и `rust-toolchain.toml` не проверялся;
- NDK 27.3.13750724 в `$ANDROID_HOME/ndk/27.3.13750724` или в `ANDROID_NDK_HOME`;
- JDK 21 в `JAVA_HOME` и компилятор C хоста (`cc` или `CC`);
- доступ к crates.io при первой сборке. Cargo проверяет архив по SHA-256 из `Cargo.lock`. `gradlew --offline` не переводит cargo в офлайн.

Задача `buildNative` пересобирает библиотеку при смене исходников и переменных `RUSTC`, `CC`, `JAVA_HOME`, `ANDROID_HOME`, `ANDROID_NDK_HOME`, `PATH`. `gradlew clean` удаляет `core/target`.

Сборка проверена только на macOS arm64. Ветка Linux в `build-native` не запускалась, Android CI нет. Пути сборки заменяются на `/core` и `/cargo`, поэтому `.so` не содержит путей пользователя и не зависит от места checkout.

## Граница JNI

Некорректный ввод — пустой или из одних пробелов, длиннее `Clarifier.LIMIT` (256) UTF-16 units или с непарным суррогатом (`Clarifier.malformed`). Kotlin возвращает для него `Malformed` и не вызывает JNI. NUL — обычный символ, его обрабатывает нормализация upstream.

`clarifyNative(text, output)` возвращает длину ответа в `output`, 0 при отсутствии уточнения или отрицательный код. C передаёт Rust два независимых буфера по 256 UTF-16 units на стеке и ограничивает ёмкость длиной `output`. Rust читает только `len`, пишет не больше `capacity` и не сохраняет указатели.

| Результат | Причина |
|---|---|
| `Reply` | положительная длина |
| `Unsupported` | 0: уточнения нет |
| `Malformed` | некорректный ввод, JNI не вызывается |
| `Unavailable` | `System.loadLibrary` не загрузил библиотеку: нет `.so` для ABI, файла или ошибка загрузчика |
| `Failed(-1)` | длина больше 256 или нулевой указатель на границе C |
| `Failed(-2)` | некорректный UTF-16 |
| `Failed(-3)` | ответ не помещается в `output` |
| `Failed(-4)` | panic в Rust; текст panic на Android теряется |
| `Failed(-5)` | ошибка JNI в мосте |
| `Failed(-6)` | библиотека загружена, но функции JNI нет |

Коды заданы в `src/lib.rs`, `bridge.c` и `NativeClarifier`. Хост-тесты проверяют -1, -2, -3, 0 и отсутствие библиотеки. Коды -4, -5 и -6 тестами не вызываются. Экспорт JNI один: `Java_local_yajarvis_nativeintegration_NativeClarifier_clarifyNative`.
