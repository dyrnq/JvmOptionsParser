# JvmOptionsParser.java

Inspired by [InstallCert](https://github.com/escline/InstallCert)
and [/etc/elasticsearch/jvm.options](https://github.com/elastic/elasticsearch/blob/main/distribution/src/config/jvm.options)

## Usage

Need to compile, first (JDK 9+):

```
javac --release 8 -d . src/main/java/JvmOptionsParser.java
```

```bash
java JvmOptionsParser <args>
```

> **Note** since Java 11, you can run it directly without compiling it first:

```
java src/main/java/JvmOptionsParser.java <args>
```

## Jar

```bash
ant

java -jar dist/JvmOptionsParser.jar <args>
```

download precompiled jar

```bash
curl -fsSL -O https://github.com/dyrnq/JvmOptionsParser/releases/download/v0.0.2/JvmOptionsParser.jar

java -jar JvmOptionsParser.jar <args>
```

> **Note** v0.0.1 contains every class file twice, which makes `unzip` fail
> with "overlapped components (possible zip bomb)". Use v0.0.2 or later.

## Args and ENV

need args pass a conf folder or file

- folder eg. `java -jar JvmOptionsParser.jar /etc/es`, then `/etc/es/jvm.options + /etc/es/jvm.options.d/*.options`.
- file eg. `java -jar JvmOptionsParser.jar /etc/es/my.options`, `then /etc/es/my.options + /etc/es/jvm.options.d/*.options`.
- env ES_JAVA_OPTS JAVA_OPTS JVM_OPTS JAVA_OPTIONS JVM_OPTIONS.

The argument is optional: when it is omitted, the `ES_PATH_CONF` environment
variable is used. `jvm.options.d` is optional as well, it is only read when the
directory is there -- exactly like Elasticsearch does it.

## Environment variables that are not read here

`JAVA_TOOL_OPTIONS`, `_JAVA_OPTIONS` and `JDK_JAVA_OPTIONS` are **not** read by
the parser. They are read by the JVM launcher, which turns them into options
for the JVM that runs the parser. So they change how the parser itself runs,
not which options it prints -- an option like `-Djava.version=99` does not even
work, `java.version` is a read-only system property.

The launcher prints a line like

```
Picked up JAVA_TOOL_OPTIONS: -Dfoo=bar
```

to standard error, so the options on standard output stay clean and
`opts=$(java -jar JvmOptionsParser.jar /etc/es)` still works.

Elasticsearch unsets the first two of them in `bin/elasticsearch-env` and
warns about it ("ignoring JAVA_TOOL_OPTIONS=...; pass JVM parameters via
ES_JAVA_OPTS"), because they would otherwise be applied to the Elasticsearch
JVM behind the user's back. `JDK_JAVA_OPTIONS` only exists from JDK 9 on and
is only read by the `java` launcher, not by other JVM tools.

## Placeholders

| placeholder       | resolves to                                     |
| ----------------- | ----------------------------------------------- |
| `${ES_PATH_CONF}` | the configuration directory that is being parsed |
| `${ES_TMPDIR}`    | the `ES_TMPDIR` environment variable            |

`${ES_PATH_CONF}` resolves to the directory of the `jvm.options` that is being
parsed, like Elasticsearch does since 8.x
(`JvmOptionsParser#determineJvmOptions`). Before that Elasticsearch resolved it
to the `ES_PATH_CONF` environment variable, which in an Elasticsearch
installation always holds the very same directory.

A placeholder that cannot be resolved is an error here. Elasticsearch leaves it
in place and lets the JVM reject the option later on, which is not an option
for a command line that is built from the output.

## Output and exit codes

The options are printed on standard output, on a single line, separated by
spaces -- the same format Elasticsearch uses. The exit code is `0` when the
options could be determined and `1` otherwise. On an error nothing is written
to standard output and the reason is written to standard error:

```bash
opts=$(java -jar JvmOptionsParser.jar /etc/es) || exit 1
java $opts -cp /etc/es/lib/* org.elasticsearch.bootstrap.Elasticsearch
```

Because the options are separated by spaces, an option that contains whitespace
cannot be represented and is rejected with an error. Elasticsearch 8.x does not
have that problem, it hands the options over to the JVM as a list of arguments
instead of as a string.

## Test

```bash
ant
bash test/e2e.sh dist/JvmOptionsParser.jar 21
```

The second argument is the major version of the JDK that is running the test.
It is passed in explicitly rather than derived from `java -version`, because
how the major version is read from the `java.version` property is part of
what is being tested, and distributions format that property differently.

CI runs this against a matrix of JDK vendors and versions, see
[.github/workflows/e2e.yml](.github/workflows/e2e.yml).

## Ref

- [JVM options syntax](https://www.elastic.co/guide/en/elasticsearch/reference/current/advanced-configuration.html#jvm-options-syntax)
- [src/config/jvm.options](https://github.com/elastic/elasticsearch/blob/main/distribution/src/config/jvm.options)
- [JvmOptionsParser, Elasticsearch 7.17.23](https://github.com/elastic/elasticsearch/blob/v7.17.23/distribution/tools/launchers/src/main/java/org/elasticsearch/tools/launchers/JvmOptionsParser.java)
- [JvmOptionsParser, Elasticsearch 8.19.0](https://github.com/elastic/elasticsearch/blob/v8.19.0/distribution/tools/server-cli/src/main/java/org/elasticsearch/server/cli/JvmOptionsParser.java)
- <https://developer.axonivy.com/doc/8.0/engine-guide/configuration/files/jvm-options.html>