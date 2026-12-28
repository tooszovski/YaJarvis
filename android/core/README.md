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

- Rust 1.100.1 с target `aarch64-linux-android`. rustup установит их по `rust-toolchain.toml`. Без rustup укажите в `RUSTC` официальный rustc 1.100.1 с std для хоста и Android: rustc из Homebrew не принимает официальный Android std (E0514);
- NDK 27.3.13750724 в `$ANDROID_HOME/ndk/27.3.13750724` или в `ANDROID_NDK_HOME`;
- JDK 21 в `JAVA_HOME` и компилятор C хоста (`cc` или `CC`);
- доступ к crates.io при первой сборке. Cargo проверяет архив по SHA-256 из `Cargo.lock`.

Поддерживаются хосты macOS и Linux. Пути сборки заменяются на `/core` и `/cargo`, поэтому `.so` не содержит путей пользователя и не зависит от места checkout.

## Граница JNI

C передаёт Rust два независимых буфера по 256 UTF-16 units на стеке. Rust читает только `len`, пишет не больше `capacity` и не сохраняет указатели. Положительная длина даёт `Reply`, ноль — `Unsupported`, ошибка, включая некорректный UTF-16 и panic, — `Unavailable`. NUL передаётся как обычный символ и обрабатывается нормализацией upstream. Экспорт JNI один: `Java_local_yajarvis_nativeintegration_NativeClarifier_clarifyNative`. Пустой ввод и ввод длиннее `Clarifier.LIMIT` Kotlin отклоняет до вызова JNI.
