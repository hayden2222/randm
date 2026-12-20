# Random Powers (Fabric, Minecraft 26.3)

Server-side mod: every player who joins gets a random power plus a matching drawback.
Players do not need to install anything.

## Build
Needs JDK 25.

    ./gradlew build        (Windows: gradlew.bat build)

The jar is in `build/libs/random-powers-1.0.0.jar` (not the `-sources` one).

## Install
Put the jar and Fabric API (for 26.3) in your server's `mods/` folder.
Server needs Fabric Loader 0.20.1+ and Java 25.

## Test
    ./gradlew runServer

## Build without installing anything (GitHub)
1. Make a free repo on github.com and upload everything in this folder (including the hidden `.github` folder).
2. Open the repo's **Actions** tab. The `build` workflow runs by itself (about 2-4 minutes).
3. Click the finished run, scroll to **Artifacts**, download `Artifacts`, and unzip it.
4. Use `random-powers-1.0.0.jar` (not the `-sources` jar).
