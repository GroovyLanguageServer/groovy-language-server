////////////////////////////////////////////////////////////////////////////////
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
// http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License
////////////////////////////////////////////////////////////////////////////////
package net.prominic.groovyls;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import org.codehaus.groovy.control.CompilationUnit;
import org.codehaus.groovy.control.CompilerConfiguration;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.FileChangeType;
import org.eclipse.lsp4j.FileEvent;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import net.prominic.groovyls.config.CompilationUnitFactory;
import net.prominic.groovyls.config.MavenClasspathResolver;

/**
 * Module scoped compilation units and debounced compilation.
 */
class GroovyServicesModuleTests {
	private static final String LANGUAGE_GROOVY = "groovy";

	@TempDir
	Path tempDir;

	private Path workspaceRoot;
	private Path moduleA;
	private Path moduleB;
	private GroovyServices services;

	@BeforeEach
	void setup() throws IOException {
		workspaceRoot = tempDir.resolve("workspace").toAbsolutePath().normalize();
		write(workspaceRoot.resolve("pom.xml"), "<project/>");

		moduleA = workspaceRoot.resolve("module-a");
		write(moduleA.resolve("pom.xml"), "<project/>");
		write(moduleA.resolve("src/main/groovy/a/AHelper.groovy"), "package a\nclass AHelper {}\n");

		moduleB = workspaceRoot.resolve("module-b");
		write(moduleB.resolve("pom.xml"), "<project/>");
		// a source file of module B that module A must not compile
		write(moduleB.resolve("src/main/groovy/b/OnlyInSourceOfB.groovy"), "package b\nclass OnlyInSourceOfB {}\n");
		// the compiled output of module B, which module A must see
		compileToDirectory(moduleB.resolve("target/classes"), "b/BType.groovy",
				"package b\nclass BType {\n  String helloFromB() { 'hi' }\n}\n");
	}

	private void createServices(long debounceMillis) {
		CompilationUnitFactory factory = new CompilationUnitFactory();
		// check the compiled output for changes on every compilation
		factory.setOutputStateCheckIntervalMillis(0);
		services = new GroovyServices(factory);
		services.setCompileDebounceMillis(debounceMillis);
		services.setWorkspaceRoot(workspaceRoot);
		services.connect(new NoOpLanguageClient());
	}

	@Test
	void testModuleRootOfFiles() {
		createServices(0);
		Assertions.assertEquals(moduleA, services.getModuleRoot(moduleA.resolve("src/main/groovy/a/X.groovy").toUri()));
		Assertions.assertEquals(moduleB, services.getModuleRoot(moduleB.resolve("src/main/groovy/b/Y.groovy").toUri()));
		Assertions.assertEquals(workspaceRoot, services.getModuleRoot(workspaceRoot.resolve("Loose.groovy").toUri()));
	}

	@Test
	void testOnlyTheModuleOfTheFileIsCompiled() throws Exception {
		createServices(0);
		String uri = open(moduleA.resolve("src/test/groovy/a/ASpec.groovy"), "package a\nclass ASpec {}\n");

		List<? extends SymbolInformation> symbols = services.symbol(new WorkspaceSymbolParams("")).get();
		Set<String> names = symbols.stream().map(SymbolInformation::getName).collect(Collectors.toSet());
		Assertions.assertTrue(names.contains("a.ASpec"), names.toString());
		Assertions.assertTrue(names.contains("a.AHelper"), names.toString());
		Assertions.assertFalse(names.contains("b.OnlyInSourceOfB"), names.toString());
		Assertions.assertNotNull(uri);
	}

	@Test
	void testOtherModulesAreResolvedFromTheirCompiledOutput() throws Exception {
		createServices(0);
		StringBuilder contents = new StringBuilder();
		contents.append("package a\n");
		contents.append("class AUser {\n");
		contents.append("  void m() {\n");
		contents.append("    b.BType bt = new b.BType()\n");
		contents.append("    bt.\n");
		contents.append("  }\n");
		contents.append("}\n");
		String uri = open(moduleA.resolve("src/main/groovy/a/AUser.groovy"), contents.toString());

		List<CompletionItem> items = complete(uri, new Position(4, 7));
		Assertions.assertTrue(items.stream().anyMatch(item -> "helloFromB".equals(item.getLabel())),
				items.stream().map(CompletionItem::getLabel).collect(Collectors.toList()).toString());
	}

	@Test
	void testClassWithMissingSuperclassOnClasspath() throws Exception {
		// Derived is on the classpath, but its superclass is not: this happens
		// when the dependencies of the other modules are not on the classpath
		compileToDirectory(moduleB.resolve("target/classes"), "b/Derived.groovy",
				"package b\nclass MissingBase {}\nclass Derived extends MissingBase {\n  String ownMethod() { 'x' }\n}\n");
		Files.delete(moduleB.resolve("target/classes/b/MissingBase.class"));
		createServices(0);

		StringBuilder contents = new StringBuilder();
		contents.append("package a\n");
		contents.append("class UsesDerived {\n");
		contents.append("  void m() {\n");
		contents.append("    b.Derived d = new b.Derived()\n");
		contents.append("    d.\n");
		contents.append("  }\n");
		contents.append("}\n");
		String uri = open(moduleA.resolve("src/main/groovy/a/UsesDerived.groovy"), contents.toString());

		List<CompletionItem> items = complete(uri, new Position(4, 6));
		Assertions.assertTrue(items.stream().anyMatch(item -> "ownMethod".equals(item.getLabel())),
				items.stream().map(CompletionItem::getLabel).collect(Collectors.toList()).toString());
		// the source ends with "d." and has a syntax error: only check that a
		// request after the completion does not fail
		Assertions.assertNotNull(documentSymbols(uri));
	}

	@Test
	void testRequestFlushesPendingCompilation() throws Exception {
		// long enough that the debounced compilation can't run by itself
		createServices(60_000);
		Path file = moduleA.resolve("src/main/groovy/a/Edited.groovy");
		String uri = open(file, "package a\nclass Edited {\n}\n");
		Assertions.assertFalse(services.hasPendingCompilation(URI.create(uri)));

		change(uri, 2, "package a\nclass Edited {\n  void addedMethod() {}\n}\n");
		Assertions.assertTrue(services.hasPendingCompilation(URI.create(uri)));

		List<String> symbols = documentSymbols(uri);
		Assertions.assertTrue(symbols.contains("addedMethod"), symbols.toString());
		Assertions.assertFalse(services.hasPendingCompilation(URI.create(uri)));
	}

	@Test
	void testChangesAreCompiledAfterDebounce() throws Exception {
		createServices(50);
		String uri = open(moduleA.resolve("src/main/groovy/a/Debounced.groovy"), "package a\nclass Debounced {\n}\n");

		// several quick changes reschedule a single compilation
		change(uri, 2, "package a\nclass Debounced {\n  void one() {}\n}\n");
		change(uri, 3, "package a\nclass Debounced {\n  void one() {}\n  void two() {}\n}\n");
		Assertions.assertTrue(services.hasPendingCompilation(URI.create(uri)));

		long deadline = System.currentTimeMillis() + 10_000;
		while (services.hasPendingCompilation(URI.create(uri)) && System.currentTimeMillis() < deadline) {
			Thread.sleep(10);
		}
		Assertions.assertFalse(services.hasPendingCompilation(URI.create(uri)));
		List<String> symbols = documentSymbols(uri);
		Assertions.assertTrue(symbols.contains("one"), symbols.toString());
		Assertions.assertTrue(symbols.contains("two"), symbols.toString());
	}

	@Test
	void testPendingCompilationOfAnotherModuleIsNotFlushed() throws Exception {
		createServices(60_000);
		String uriA = open(moduleA.resolve("src/main/groovy/a/InA.groovy"), "package a\nclass InA {}\n");
		String uriB = open(moduleB.resolve("src/main/groovy/b/InB.groovy"), "package b\nclass InB {}\n");

		change(uriA, 2, "package a\nclass InA {\n  void changed() {}\n}\n");
		documentSymbols(uriB);
		Assertions.assertTrue(services.hasPendingCompilation(URI.create(uriA)));
		Assertions.assertTrue(documentSymbols(uriA).contains("changed"));
	}

	@Test
	void testWatchedFileChangeDoesNotThrow() throws Exception {
		createServices(0);
		String uri = open(moduleA.resolve("src/main/groovy/a/Watched.groovy"), "package a\nclass Watched {}\n");
		Path newFile = moduleA.resolve("src/main/groovy/a/Created.groovy");
		write(newFile, "package a\nclass Created {}\n");
		Path otherModuleFile = moduleB.resolve("src/main/groovy/b/Other.groovy");
		write(otherModuleFile, "package b\nclass Other {}\n");
		services.didChangeWatchedFiles(new DidChangeWatchedFilesParams(java.util.Arrays.asList(
				new FileEvent(newFile.toUri().toString(), FileChangeType.Created),
				new FileEvent(otherModuleFile.toUri().toString(), FileChangeType.Created))));

		List<? extends SymbolInformation> symbols = services.symbol(new WorkspaceSymbolParams("")).get();
		Set<String> names = symbols.stream().map(SymbolInformation::getName).collect(Collectors.toSet());
		Assertions.assertTrue(names.contains("a.Created"), names.toString());
		Assertions.assertFalse(names.contains("b.Other"), names.toString());

		services.didChangeWatchedFiles(new DidChangeWatchedFilesParams(Collections.singletonList(
				new FileEvent(moduleA.resolve("pom.xml").toUri().toString(), FileChangeType.Changed))));
		Assertions.assertFalse(documentSymbols(uri).isEmpty());
	}

	@Test
	void testRebuiltOutputOfAnotherModuleIsReloaded() throws Exception {
		createServices(0);
		StringBuilder contents = new StringBuilder();
		contents.append("package a\n");
		contents.append("class AReloads {\n");
		contents.append("  void m() {\n");
		contents.append("    b.BType bt = new b.BType()\n");
		contents.append("    bt.\n");
		contents.append("  }\n");
		contents.append("}\n");
		String uri = open(moduleA.resolve("src/main/groovy/a/AReloads.groovy"), contents.toString());
		Assertions.assertTrue(labels(complete(uri, new Position(4, 7))).contains("helloFromB"));

		// like "mvn clean compile" of module B, with a changed class
		deleteRecursively(moduleB.resolve("target"));
		compileToDirectory(moduleB.resolve("target/classes"), "b/BType.groovy",
				"package b\nclass BType {\n  String rebuiltMethod() { 'hi' }\n}\n");
		touchLater(moduleB.resolve("target"));

		change(uri, 2, contents.toString());
		List<String> labels = labels(complete(uri, new Position(4, 7)));
		Assertions.assertTrue(labels.contains("rebuiltMethod"), labels.toString());
		Assertions.assertFalse(labels.contains("helloFromB"), labels.toString());
	}

	@Test
	void testMavenDependenciesOfTheModuleAreLoadedWhenResolved() throws Exception {
		Path dependency = tempDir.resolve("repository/dep-classes");
		compileToDirectory(dependency, "dep/DepType.groovy",
				"package dep\nclass DepType {\n  String fromDependency() { 'x' }\n}\n");
		MavenClasspathResolver resolver = new MavenClasspathResolver(tempDir.resolve("cache")) {
			@Override
			protected boolean runMaven(Path workspace, Path module, Path outputFile, Path logFile) {
				if (!module.equals(moduleA)) {
					return false;
				}
				try {
					write(outputFile, dependency.toString());
				} catch (IOException e) {
					return false;
				}
				return true;
			}
		};
		CompilationUnitFactory factory = new CompilationUnitFactory();
		factory.setOutputStateCheckIntervalMillis(0);
		factory.setMavenClasspathResolver(resolver);
		services = new GroovyServices(factory);
		services.setCompileDebounceMillis(0);
		services.setWorkspaceRoot(workspaceRoot);
		services.connect(new NoOpLanguageClient());

		StringBuilder contents = new StringBuilder();
		contents.append("package a\n");
		contents.append("class UsesDependency {\n");
		contents.append("  void m() {\n");
		contents.append("    dep.DepType d = new dep.DepType()\n");
		contents.append("    d.\n");
		contents.append("  }\n");
		contents.append("}\n");
		String uri = open(moduleA.resolve("src/main/groovy/a/UsesDependency.groovy"), contents.toString());

		// Maven runs in the background, and the module is compiled again when
		// its classpath is ready
		List<String> labels = Collections.emptyList();
		long deadline = System.currentTimeMillis() + 30_000;
		while (System.currentTimeMillis() < deadline) {
			labels = labels(complete(uri, new Position(4, 6)));
			if (labels.contains("fromDependency")) {
				break;
			}
			Thread.sleep(100);
		}
		Assertions.assertTrue(labels.contains("fromDependency"), labels.toString());
	}

	@Test
	void testRequestsDoNotBlockTheCallerAndCancelledRequestsAreSkipped() throws Exception {
		java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
		java.util.concurrent.atomic.AtomicBoolean block = new java.util.concurrent.atomic.AtomicBoolean();
		java.util.concurrent.atomic.AtomicInteger compilations = new java.util.concurrent.atomic.AtomicInteger();
		CompilationUnitFactory factory = new CompilationUnitFactory() {
			@Override
			public net.prominic.groovyls.compiler.control.GroovyLSCompilationUnit create(Path workspaceRoot,
					Path moduleRoot, net.prominic.groovyls.util.FileContentsTracker fileContentsTracker,
					Set<URI> changedUris) {
				compilations.incrementAndGet();
				if (block.get()) {
					try {
						release.await();
					} catch (InterruptedException e) {
						Thread.currentThread().interrupt();
					}
				}
				return super.create(workspaceRoot, moduleRoot, fileContentsTracker, changedUris);
			}
		};
		factory.setOutputStateCheckIntervalMillis(0);
		services = new GroovyServices(factory);
		services.setCompileDebounceMillis(0);
		services.setWorkspaceRoot(workspaceRoot);
		services.connect(new NoOpLanguageClient());
		String uriA = open(moduleA.resolve("src/main/groovy/a/First.groovy"), "package a\nclass First {}\n");
		String uriB = open(moduleA.resolve("src/main/groovy/a/Second.groovy"), "package a\nclass Second {}\n");
		Assertions.assertFalse(documentSymbols(uriB).isEmpty());
		int before = compilations.get();

		// the compilation of this change hangs until it is released
		block.set(true);
		change(uriB, 2, "package a\nclass Second {\n  void m() {}\n}\n");
		// another file of the module, which a request would compile again
		CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> cancelled = services
				.documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uriA)));
		CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> answered = services
				.documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uriB)));
		Assertions.assertFalse(cancelled.isDone());
		Assertions.assertFalse(answered.isDone());
		cancelled.cancel(true);
		block.set(false);
		release.countDown();

		List<Either<SymbolInformation, DocumentSymbol>> symbols = answered.get(30, java.util.concurrent.TimeUnit.SECONDS);
		Assertions.assertTrue(symbols.stream().anyMatch(symbol -> "m".equals(symbol.isLeft()
				? symbol.getLeft().getName() : symbol.getRight().getName())), symbols.toString());
		// only the change was compiled: the cancelled request did not run
		Assertions.assertEquals(before + 1, compilations.get());
	}

	// --- helpers

	private String open(Path file, String contents) {
		String uri = file.toUri().toString();
		services.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, LANGUAGE_GROOVY, 1, contents)));
		return uri;
	}

	private void change(String uri, int version, String contents) {
		services.didChange(new DidChangeTextDocumentParams(new VersionedTextDocumentIdentifier(uri, version),
				Collections.singletonList(new TextDocumentContentChangeEvent(contents))));
	}

	private List<String> documentSymbols(String uri) throws Exception {
		List<Either<SymbolInformation, DocumentSymbol>> symbols = services
				.documentSymbol(new DocumentSymbolParams(new TextDocumentIdentifier(uri))).get();
		return symbols.stream().map(symbol -> symbol.isLeft() ? symbol.getLeft().getName() : symbol.getRight().getName())
				.collect(Collectors.toList());
	}

	private List<CompletionItem> complete(String uri, Position position) throws Exception {
		return services.completion(new CompletionParams(new TextDocumentIdentifier(uri), position)).get().getLeft();
	}

	private static List<String> labels(List<CompletionItem> items) {
		return items.stream().map(CompletionItem::getLabel).collect(Collectors.toList());
	}

	private static void deleteRecursively(Path dir) throws IOException {
		try (java.util.stream.Stream<Path> paths = Files.walk(dir)) {
			for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).collect(Collectors.toList())) {
				Files.delete(path);
			}
		}
	}

	/** Makes sure the modification time differs, whatever the file system resolution. */
	private static void touchLater(Path path) throws IOException {
		Files.setLastModifiedTime(path, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 60_000));
	}

	private static void write(Path file, String contents) throws IOException {
		Files.createDirectories(file.getParent());
		Files.write(file, contents.getBytes(StandardCharsets.UTF_8));
	}

	private static void compileToDirectory(Path targetDirectory, String name, String source) throws IOException {
		Files.createDirectories(targetDirectory);
		CompilerConfiguration config = new CompilerConfiguration();
		config.setTargetDirectory(targetDirectory.toFile());
		CompilationUnit unit = new CompilationUnit(config);
		unit.addSource(name, source);
		unit.compile();
	}

	private static class NoOpLanguageClient implements LanguageClient {
		@Override
		public void telemetryEvent(Object object) {
		}

		@Override
		public CompletableFuture<MessageActionItem> showMessageRequest(ShowMessageRequestParams requestParams) {
			return null;
		}

		@Override
		public void showMessage(MessageParams messageParams) {
		}

		@Override
		public void publishDiagnostics(PublishDiagnosticsParams diagnostics) {
		}

		@Override
		public void logMessage(MessageParams message) {
		}
	}
}
