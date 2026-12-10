package net.prominic.groovyls;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.MessageActionItem;
import org.eclipse.lsp4j.MessageParams;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.ReferenceContext;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.ShowMessageRequestParams;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TextDocumentItem;
import org.eclipse.lsp4j.services.LanguageClient;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import net.prominic.groovyls.config.CompilationUnitFactory;

/**
 * References must find every usage of a symbol, and only usages of that symbol.
 * getReferences() skips nodes whose name cannot match before resolving them, so
 * these tests guard that the skip never drops a real reference.
 */
class GroovyServicesReferencesTests {
	private static final String LANGUAGE_GROOVY = "groovy";
	private static final String PATH_WORKSPACE = "./build/test_workspace/";
	private static final String PATH_SRC = "./src/main/groovy";

	// line numbers are 0-based, as LSP positions are
	private static final String SOURCE = String.join("\n",
			"class Refs {", // 0
			"  int count", // 1
			"  Refs() {}", // 2
			"  void bump(int n) {", // 3
			"    int local = n", // 4
			"    local = local + 1", // 5
			"    count = local", // 6
			"    this.count = 2", // 7
			"    bump(3)", // 8
			"    this.bump(4)", // 9
			"    Refs other = new Refs()", // 10
			"    other.count = n", // 11
			"    int count2 = 0", // 12
			"  }", // 13
			"}");

	private GroovyServices services;
	private Path srcRoot;
	private String uri;

	@BeforeEach
	void setup() {
		Path workspaceRoot = Paths.get(System.getProperty("user.dir")).resolve(PATH_WORKSPACE);
		srcRoot = workspaceRoot.resolve(PATH_SRC);
		if (!Files.exists(srcRoot)) {
			srcRoot.toFile().mkdirs();
		}
		services = new GroovyServices(new CompilationUnitFactory());
		services.setWorkspaceRoot(workspaceRoot);
		services.connect(new LanguageClient() {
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
		});
		uri = srcRoot.resolve("Refs.groovy").toUri().toString();
		services.didOpen(new DidOpenTextDocumentParams(new TextDocumentItem(uri, LANGUAGE_GROOVY, 1, SOURCE)));
	}

	@AfterEach
	void tearDown() {
		services = null;
		srcRoot = null;
	}

	private List<String> referenceStarts(int line, int character) throws Exception {
		ReferenceParams params = new ReferenceParams(new TextDocumentIdentifier(uri), new Position(line, character),
				new ReferenceContext(true));
		return services.references(params).get().stream()
				.map(location -> location.getRange().getStart().getLine() + ":"
						+ location.getRange().getStart().getCharacter())
				.sorted().collect(Collectors.toList());
	}

	@Test
	void testLocalVariableReferences() throws Exception {
		Assertions.assertEquals(Arrays.asList("4:8", "5:12", "5:4", "6:12"), referenceStarts(5, 4));
	}

	@Test
	void testParameterReferences() throws Exception {
		Assertions.assertEquals(Arrays.asList("11:18", "3:12", "4:16"), referenceStarts(4, 16));
	}

	@Test
	void testMethodReferences() throws Exception {
		Assertions.assertEquals(Arrays.asList("3:2", "8:4", "9:9"), referenceStarts(3, 7));
	}

	@Test
	void testPropertyReferences() throws Exception {
		Assertions.assertEquals(Arrays.asList("11:10", "1:2", "7:9"), referenceStarts(7, 9));
	}

	@Test
	void testClassReferences() throws Exception {
		Assertions.assertEquals(Arrays.asList("0:0", "10:4", "10:4"), referenceStarts(10, 4));
	}

	@Test
	void testConstructorReferences() throws Exception {
		Assertions.assertEquals(Arrays.asList("10:17", "2:2"), referenceStarts(10, 18));
	}
}
