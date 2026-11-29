# Groovy Language Server

A [language server](https://microsoft.github.io/language-server-protocol/) for [Groovy](http://groovy-lang.org/). It is designed specifically for [Moonshine IDE](https://moonshine-ide.com), but it may work in other editors and environments.

The following language server protocol requests are currently supported:

- completion
- definition
- documentSymbol
- hover
- references
- rename
- signatureHelp
- symbol
- typeDefinition

The following configuration options are supported:

- groovy.java.home (`string` - sets a custom JDK path)
- groovy.classpath (`string[]` - sets a custom classpath to include _.jar_ files)

When `groovy.classpath` is not set, the dependencies of each Maven module (a folder with a `pom.xml` and a `src` folder) are found in the background with `mvn dependency:build-classpath`. The Maven wrapper (`mvnw`) of the module or of a parent folder is used when there is one, otherwise the command in the `GROOVYLS_MAVEN` environment variable, otherwise `mvn` from the `PATH`. The result is cached in the temporary directory, and computed again when a `pom.xml` of the module or of its parents changes. Set the `GROOVYLS_MAVEN_CLASSPATH` environment variable to `false` to turn this off.

## Build

To build from the command line, run the following command:

```sh
./gradlew build
```

This will create _build/libs/groovy-language-server-all.jar_.

## Run

To run the language server, use the following command:

```sh
java -jar groovy-language-server-all.jar
```

Language server protocol messages are passed using standard I/O by default.

## Editors and IDEs

A sample language extension for Visual Studio Code is available in the _vscode-extension_ directory. There are no plans to release this extension to the VSCode Marketplace.

Instructions for setting up the language server in Sublime Text is available in the _sublime-text_ directory. Configuring the language server in other editors will likely be very similar.

Moonshine IDE natively provides a Grails project type that automatically configures the language server.
