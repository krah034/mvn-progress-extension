# Maven multi-module progress bar

This repository contains `progress-extension`, a reusable Maven core extension that registers an `EventSpy` and emits Windows Terminal `OSC 9;4` progress updates.

The extension writes the control sequences directly from Java:

```text
ESC ] 9 ; 4 ; <state> ; <percent> BEL
ESC ] 0 ; <title> BEL
```

That is equivalent to shell examples such as:

- Bash: `echo -ne "\033]9;4;1;50\a"`
- PowerShell: `Write-Host -NoNewline ("`e]9;4;1;50`a")`


## Quick start

1. Install the reusable core extension:

   ```bash
   mvn install
   ```

2. Register the extension in Maven. You can choose one of the following methods:

   a. Via extension jar in `${maven.home}/lib/ext`:

   Copy `terminal-progress-eventspy-1.0-SNAPSHOT.jar` to the `lib/ext` directory of your Maven installation (requires write access to Maven installation):

      ```bash
      cp target/terminal-progress-eventspy*.jar ${maven.home}/lib/ext
      ```

   b. Via CLI argument (recommended for quick testing):
      
      ```bash
      mvn -Dmaven.ext.class.path=path/to/terminal-progress-eventspy.jar <goals>
      ```
      Replace `path/to/terminal-progress-eventspy.jar` with the actual path to the jar file.

   c. Via `.mvn/extensions.xml` file:
      
      Add the following to your project's `.mvn/extensions.xml`:
      
      ```xml
      <?xml version="1.0" encoding="UTF-8"?>
      <extensions>
        <extension>
          <groupId>de.arvato.systems.build</groupId>
          <artifactId>terminal-progress-eventspy</artifactId>
          <version>1.0-SNAPSHOT</version>
        </extension>
      </extensions>
      ```

Inside Windows Terminal, the tab and taskbar progress should advance in percentage steps while the multi-module project is building. The terminal title is updated once per second with a smoothed percentage and ETA.

## Project layout

```text
.
|-- pom.xml
`-- src\main\...
```

## Reusing the extension in a larger project

1. Publish or install `de.arvato.systems.build:terminal-progress-eventspy:1.0-SNAPSHOT`.
2. Add an `.mvn\extensions.xml` file to the root of the Maven project that should show progress:

   ```xml
   <?xml version="1.0" encoding="UTF-8"?>
   <extensions>
     <extension>
       <groupId>de.arvato.systems.build</groupId>
       <artifactId>terminal-progress-eventspy</artifactId>
       <version>1.0-SNAPSHOT</version>
     </extension>
   </extensions>
   ```

3. Run Maven in Windows Terminal.

### Runtime properties

The extension is meant to be reusable supports a few simple switches through JVM system properties:

| Property                         | Default                       | Meaning                                                            |
|----------------------------------|-------------------------------|--------------------------------------------------------------------|
| `wt.progress.enabled`            | `true` if `WT_SESSION` exists | Turns emission on or off explicitly.                               |
| `wt.progress.includePomProjects` | `false`                       | Counts `pom` packaging projects in the percentage calculation.     |
| `wt.progress.clearOnEnd`         | `true`                        | Sends `OSC 9;4;0;0` when the build ends.                           |
| `wt.progress.title.enabled`      | `true`                        | Updates terminal title with build percentage and ETA every second. |
| `wt.progress.title.prefix`       | `Maven build`                 | Prefix text for the generated terminal title.                      |
| `wt.progress.title.resetValue`   | empty string                  | Value sent through `OSC 0` when the build finishes.                |

If you need the extension outside Windows Terminal, force it on with:

```powershell
mvn -Dwt.progress.enabled=true test
```

## Title reset behavior

Windows Terminal supports setting the title with `OSC 0`, but it does not provide a matching sequence that restores the profile's default title. Because of that, the extension resets the title by sending an empty title by default.

If you prefer a specific post-build title, configure it explicitly:

```powershell
mvn -Dwt.progress.title.resetValue="PowerShell" test
```

For the live title updates to be visible, the terminal profile must allow application-driven titles, so `suppressApplicationTitle` should not be `true`.
