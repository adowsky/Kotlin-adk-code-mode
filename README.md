# Kotlin ADK Code Mode

Minimalny projekt JVM z Google ADK dla Kotlina. Build używa Gradle Wrappera,
zwykłego JDK 25 i GraalJS Community jako osadzonego runtime JavaScript.
GraalJS i Graal Compiler są przypięte do wersji `25.0.4.1`; ta konfiguracja
została sprawdzona z Eclipse Temurin `25.0.5.1+2` i uruchamia JVMCI.

## Wymagania

- JDK 25 (np. Adoptium; ustaw `JAVA_HOME` na katalog JDK i dodaj `$JAVA_HOME/bin` do `PATH`).
- `GRADLE_USER_HOME` wskazujące na katalog, do którego można zapisywać.
- Klucz Gemini ustawiony w `GOOGLE_API_KEY`.

## Uruchomienie

```bash
./gradlew run
```

Przy starcie program uruchamia ograniczony kontekst GraalJS, a potem agenta
ADK z przykładowym narzędziem `getCurrentTime`. Kontekst blokuje dostęp do
hosta, I/O i tworzenie wątków. To nie zastępuje izolacji procesu lub systemu
operacyjnego przy uruchamianiu niezaufanego kodu. Przed uruchomieniem ustaw
`GOOGLE_API_KEY` w środowisku; klucza nie zapisujemy w repozytorium.

## Licencja

Projekt używa MITNC-1.1 z propozycji [the-shop/mitnc#59](https://github.com/the-shop/mitnc/pull/59).
Licencja zawiera ograniczenia dotyczące Anthropic i działań przez nią wspieranych.
