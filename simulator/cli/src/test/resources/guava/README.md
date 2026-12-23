`rewritten.dex` is what `BundledGuavaTest` reads: the classes in `src/`, a stand-in for an app's
Guava. To rebuild it from this directory:

```
javac --release 8 -d /tmp/guava $(find src -name '*.java')
d8 --release --min-api 26 --output /tmp $(find /tmp/guava -name '*.class') && mv /tmp/classes.dex rewritten.dex
```
