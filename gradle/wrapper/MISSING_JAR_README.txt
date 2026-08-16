gradle-wrapper.jar is NOT included in this ZIP.

gradlew and gradlew.bat (the launcher scripts) are included and are the
standard, unmodified Gradle wrapper scripts. But gradle-wrapper.jar is a
compiled binary that Gradle normally downloads/generates over the network
(`gradle wrapper`), and this build environment has no network access and no
local Gradle install to derive it from — so it genuinely cannot be produced
here.

This is a one-time, automatic fix on your end:
- Open the project in Android Studio — it detects the missing wrapper jar
  and offers to regenerate it automatically, OR
- If you have Gradle installed locally, run `gradle wrapper --gradle-version 8.7`
  from the project root, which will create this jar for you.

After that, `./gradlew` will work normally on every subsequent build.
