JDK_HOME := $(shell /usr/libexec/java_home -v 21 2>/dev/null || echo "$(JAVA_HOME)")
JAVAC := $(if $(JDK_HOME),$(JDK_HOME)/bin/javac,javac)
JAVA := $(if $(JDK_HOME),$(JDK_HOME)/bin/java,java)

MAIN_SRC := $(shell find src/main/java -name '*.java')
TEST_SRC := $(shell find src/test/java -name '*.java')
MAIN_OUT := out/main
TEST_OUT := out/test
LIB_CP := lib/*

.PHONY: build test run loadtest clean

build:
	@mkdir -p $(MAIN_OUT)
	$(JAVAC) --release 21 -cp "$(LIB_CP)" -d $(MAIN_OUT) $(MAIN_SRC)
	@mkdir -p $(MAIN_OUT)/web $(MAIN_OUT)/assets
	@cp -r src/main/resources/web/* $(MAIN_OUT)/web/
	@cp -r assets/* $(MAIN_OUT)/assets/

test: build
	@mkdir -p $(TEST_OUT)
	$(JAVAC) --release 21 -cp "$(MAIN_OUT):$(LIB_CP)" -d $(TEST_OUT) $(TEST_SRC)
	$(JAVA) -ea -cp "$(MAIN_OUT):$(TEST_OUT):$(LIB_CP)" com.urlshortener.UrlShortenerTest

run: build
	$(JAVA) -cp "$(MAIN_OUT):$(LIB_CP)" com.urlshortener.Main

URL ?= http://localhost:8080/health
N ?= 200
C ?= 20
loadtest: build
	$(JAVA) -cp "$(MAIN_OUT):$(LIB_CP)" com.urlshortener.loadtest.LoadTester "$(URL)" $(N) $(C)

clean:
	rm -rf out data
