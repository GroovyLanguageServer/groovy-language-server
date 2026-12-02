////////////////////////////////////////////////////////////////////////////////
// Copyright 2022 Prominic.NET, Inc.
//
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
//
// Author: Prominic.NET, Inc.
// No warranty of merchantability or fitness of any kind.
// Use this software at your own risk.
////////////////////////////////////////////////////////////////////////////////
package net.prominic.groovyls;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import org.codehaus.groovy.GroovyBugError;
import org.codehaus.groovy.ast.ASTNode;
import org.codehaus.groovy.control.CompilationFailedException;
import org.codehaus.groovy.control.ErrorCollector;
import org.codehaus.groovy.control.Phases;
import org.codehaus.groovy.control.messages.Message;
import org.codehaus.groovy.control.messages.SyntaxErrorMessage;
import org.codehaus.groovy.syntax.SyntaxException;
import org.eclipse.lsp4j.CompletionItem;
import org.eclipse.lsp4j.CompletionList;
import org.eclipse.lsp4j.CompletionParams;
import org.eclipse.lsp4j.DefinitionParams;
import org.eclipse.lsp4j.Diagnostic;
import org.eclipse.lsp4j.DiagnosticSeverity;
import org.eclipse.lsp4j.DidChangeConfigurationParams;
import org.eclipse.lsp4j.DidChangeTextDocumentParams;
import org.eclipse.lsp4j.DidChangeWatchedFilesParams;
import org.eclipse.lsp4j.DidCloseTextDocumentParams;
import org.eclipse.lsp4j.DidOpenTextDocumentParams;
import org.eclipse.lsp4j.DidSaveTextDocumentParams;
import org.eclipse.lsp4j.DocumentSymbol;
import org.eclipse.lsp4j.DocumentSymbolParams;
import org.eclipse.lsp4j.Hover;
import org.eclipse.lsp4j.HoverParams;
import org.eclipse.lsp4j.Location;
import org.eclipse.lsp4j.LocationLink;
import org.eclipse.lsp4j.Position;
import org.eclipse.lsp4j.PublishDiagnosticsParams;
import org.eclipse.lsp4j.Range;
import org.eclipse.lsp4j.ReferenceParams;
import org.eclipse.lsp4j.RenameParams;
import org.eclipse.lsp4j.SignatureHelp;
import org.eclipse.lsp4j.SignatureHelpParams;
import org.eclipse.lsp4j.SymbolInformation;
import org.eclipse.lsp4j.TextDocumentContentChangeEvent;
import org.eclipse.lsp4j.TextDocumentIdentifier;
import org.eclipse.lsp4j.TypeDefinitionParams;
import org.eclipse.lsp4j.VersionedTextDocumentIdentifier;
import org.eclipse.lsp4j.WorkspaceEdit;
import org.eclipse.lsp4j.WorkspaceSymbolParams;
import org.eclipse.lsp4j.jsonrpc.messages.Either;
import org.eclipse.lsp4j.services.LanguageClient;
import org.eclipse.lsp4j.services.LanguageClientAware;
import org.eclipse.lsp4j.services.TextDocumentService;
import org.eclipse.lsp4j.services.WorkspaceService;

import groovy.lang.GroovyClassLoader;
import io.github.classgraph.ClassGraph;
import io.github.classgraph.ClassGraphException;
import io.github.classgraph.ScanResult;
import net.prominic.groovyls.compiler.ast.ASTNodeVisitor;
import net.prominic.groovyls.compiler.control.GroovyLSCompilationUnit;
import net.prominic.groovyls.config.CompilationUnitFactory;
import net.prominic.groovyls.config.ICompilationUnitFactory;
import net.prominic.groovyls.config.MavenClasspathResolver;
import net.prominic.groovyls.config.ModuleLocator;
import net.prominic.groovyls.providers.CompletionProvider;
import net.prominic.groovyls.providers.DefinitionProvider;
import net.prominic.groovyls.providers.DocumentSymbolProvider;
import net.prominic.groovyls.providers.HoverProvider;
import net.prominic.groovyls.providers.ReferenceProvider;
import net.prominic.groovyls.providers.RenameProvider;
import net.prominic.groovyls.providers.SignatureHelpProvider;
import net.prominic.groovyls.providers.TypeDefinitionProvider;
import net.prominic.groovyls.providers.WorkspaceSymbolProvider;
import net.prominic.groovyls.util.FileContentsTracker;
import net.prominic.groovyls.util.GroovyLanguageServerUtils;
import net.prominic.lsp.utils.Positions;

public class GroovyServices implements TextDocumentService, WorkspaceService, LanguageClientAware {
	private static final Pattern PATTERN_CONSTRUCTOR_CALL = Pattern.compile(".*new \\w*$");

	public static final long DEFAULT_COMPILE_DEBOUNCE_MILLIS = 300;

	/**
	 * The compilation state of one module of the workspace (or of the whole
	 * workspace, when the file does not belong to a module).
	 */
	private static class ModuleContext {
		final Path root;
		GroovyLSCompilationUnit compilationUnit;
		ASTNodeVisitor astVisitor;
		URI previousContext;
		Map<URI, List<Diagnostic>> prevDiagnosticsByFile;
		GroovyClassLoader classLoader;
		ScanResult classGraphScanResult;

		ModuleContext(Path root) {
			this.root = root;
		}
	}

	private static void closeScanResult(ModuleContext context) {
		if (context.classGraphScanResult != null) {
			context.classGraphScanResult.close();
			context.classGraphScanResult = null;
		}
	}

	private static class PendingCompilation {
		final URI contextURI;
		ScheduledFuture<?> future;

		PendingCompilation(URI contextURI) {
			this.contextURI = contextURI;
		}
	}

	private LanguageClient languageClient;

	private Path workspaceRoot;
	private ICompilationUnitFactory compilationUnitFactory;
	private FileContentsTracker fileContentsTracker = new FileContentsTracker();

	/**
	 * Guards the compilation units and the AST visitors: a module is compiled
	 * on the LSP thread or, after a debounced didChange, on the compile
	 * executor thread.
	 */
	private final Object compileLock = new Object();
	private final Map<Path, ModuleContext> moduleContexts = new HashMap<>();
	private final Map<Path, PendingCompilation> pendingCompilations = new HashMap<>();
	private final Map<Path, Path> moduleRootByDirectory = new ConcurrentHashMap<>();
	private ModuleContext lastContext = null;
	private ScheduledExecutorService compileExecutor = null;
	private volatile long compileDebounceMillis = DEFAULT_COMPILE_DEBOUNCE_MILLIS;

	/**
	 * Runs the notifications and the requests one at a time, in the order they
	 * arrive, so that the thread that reads the LSP messages is never busy
	 * compiling: it can read a $/cancelRequest while a request runs, and a
	 * request that was cancelled before it started is skipped.
	 */
	private final ExecutorService requestExecutor = Executors.newSingleThreadExecutor(runnable -> {
		Thread thread = new Thread(runnable, "groovyls-requests");
		thread.setDaemon(true);
		return thread;
	});

	public GroovyServices(ICompilationUnitFactory factory) {
		compilationUnitFactory = factory;
		if (factory instanceof CompilationUnitFactory) {
			MavenClasspathResolver resolver = ((CompilationUnitFactory) factory).getMavenClasspathResolver();
			if (resolver != null) {
				resolver.setListener(this::onModuleClasspathChanged);
			}
		}
	}

	/**
	 * Maven found the dependencies of a module in the background: compile the
	 * module again with them, if it was compiled already.
	 */
	private void onModuleClasspathChanged(Path moduleRoot) {
		synchronized (compileLock) {
			for (ModuleContext context : moduleContexts.values()) {
				if (context.root == null || context.compilationUnit == null
						|| !context.root.toAbsolutePath().normalize().equals(moduleRoot)) {
					continue;
				}
				cancelPendingCompilation(context.root);
				try {
					compileAndVisitAST(context, context.previousContext);
				} catch (Throwable e) {
					System.err.println("Unexpected exception in language server when compiling Groovy.");
					e.printStackTrace(System.err);
				}
			}
		}
	}

	public void setWorkspaceRoot(Path workspaceRoot) {
		synchronized (compileLock) {
			cancelAllPendingCompilations();
			this.workspaceRoot = workspaceRoot;
			moduleContexts.clear();
			moduleRootByDirectory.clear();
			lastContext = null;
			compilationUnitFactory.invalidateCompilationUnit();
		}
	}

	/**
	 * Sets how long a module must go without changes before it is compiled
	 * after didChange. Zero or less compiles on every change.
	 */
	public void setCompileDebounceMillis(long compileDebounceMillis) {
		this.compileDebounceMillis = compileDebounceMillis;
	}

	/**
	 * Returns the root of the module that owns the file, which selects the
	 * compilation unit of the file. Null when there is no workspace root.
	 */
	public Path getModuleRoot(URI uri) {
		if (workspaceRoot == null) {
			return null;
		}
		final Path filePath;
		try {
			filePath = Paths.get(uri);
		} catch (Exception e) {
			return workspaceRoot;
		}
		Path dir = filePath.getParent();
		if (dir == null) {
			return workspaceRoot;
		}
		final Path root = workspaceRoot;
		return moduleRootByDirectory.computeIfAbsent(dir, key -> ModuleLocator.findModuleRoot(root, filePath));
	}

	/**
	 * Returns true when a debounced compilation of the module that owns the
	 * file is waiting to run.
	 */
	public boolean hasPendingCompilation(URI uri) {
		// waits for the notifications that are queued before this call
		return request(() -> {
			synchronized (compileLock) {
				return CompletableFuture.completedFuture(pendingCompilations.containsKey(getModuleRoot(uri)));
			}
		}).join();
	}

	@Override
	public void connect(LanguageClient client) {
		languageClient = client;
	}

	// --- NOTIFICATIONS

	@Override
	public void didOpen(DidOpenTextDocumentParams params) {
		notification(() -> {
			fileContentsTracker.didOpen(params);
			URI uri = URI.create(params.getTextDocument().getUri());
			synchronized (compileLock) {
				ModuleContext context = getModuleContext(uri);
				cancelPendingCompilation(context.root);
				compileAndVisitAST(context, uri);
			}
		});
	}

	@Override
	public void didChange(DidChangeTextDocumentParams params) {
		notification(() -> applyChange(params));
	}

	/**
	 * Records a change immediately, but compiles the module only when the
	 * changes stop, or earlier if a request needs its AST.
	 */
	private void applyChange(DidChangeTextDocumentParams params) {
		fileContentsTracker.didChange(params);
		URI uri = URI.create(params.getTextDocument().getUri());
		scheduleCompilation(uri);
	}

	@Override
	public void didClose(DidCloseTextDocumentParams params) {
		notification(() -> {
			fileContentsTracker.didClose(params);
			URI uri = URI.create(params.getTextDocument().getUri());
			scheduleCompilation(uri);
		});
	}

	@Override
	public void didSave(DidSaveTextDocumentParams params) {
		// nothing to handle on save at this time
	}

	@Override
	public void didChangeWatchedFiles(DidChangeWatchedFilesParams params) {
		notification(() -> applyWatchedFileChanges(params));
	}

	private void applyWatchedFileChanges(DidChangeWatchedFilesParams params) {
		Set<URI> urisWithChanges = params.getChanges().stream().map(fileEvent -> URI.create(fileEvent.getUri()))
				.collect(Collectors.toSet());
		synchronized (compileLock) {
			if (urisWithChanges.stream().anyMatch(GroovyServices::isBuildFile)) {
				// modules, or their output folders, may have changed
				moduleRootByDirectory.clear();
				compilationUnitFactory.invalidateCompilationUnit();
				rebuildAllModuleContexts();
				return;
			}
			Set<Path> affectedModules = new HashSet<>();
			for (URI uri : urisWithChanges) {
				Path moduleRoot = getModuleRoot(uri);
				ModuleContext context = moduleContexts.get(moduleRoot);
				// a module that was never compiled will see the change when
				// its compilation unit is created
				if (context == null || context.compilationUnit == null) {
					continue;
				}
				fileContentsTracker.forceChanged(uri);
				affectedModules.add(moduleRoot);
			}
			for (Path moduleRoot : affectedModules) {
				ModuleContext context = moduleContexts.get(moduleRoot);
				cancelPendingCompilation(moduleRoot);
				compileAndVisitAST(context, context.previousContext);
			}
		}
	}

	private static boolean isBuildFile(URI uri) {
		String path = uri.getPath();
		return path != null && (path.endsWith("/pom.xml") || path.endsWith("/build.gradle")
				|| path.endsWith("/build.gradle.kts"));
	}

	@Override
	public void didChangeConfiguration(DidChangeConfigurationParams params) {
		if (!(params.getSettings() instanceof JsonObject)) {
			return;
		}
		JsonObject settings = (JsonObject) params.getSettings();
		notification(() -> updateClasspath(settings));
	}

	private void updateClasspath(JsonObject settings) {
		List<String> classpathList = new ArrayList<>();

		if (settings.has("groovy") && settings.get("groovy").isJsonObject()) {
			JsonObject groovy = settings.get("groovy").getAsJsonObject();
			if (groovy.has("classpath") && groovy.get("classpath").isJsonArray()) {
				JsonArray classpath = groovy.get("classpath").getAsJsonArray();
				classpath.forEach(element -> {
					classpathList.add(element.getAsString());
				});
			}
		}

		synchronized (compileLock) {
			if (!classpathList.equals(compilationUnitFactory.getAdditionalClasspathList())) {
				compilationUnitFactory.setAdditionalClasspathList(classpathList);
				rebuildAllModuleContexts();
			}
		}
	}

	// --- REQUESTS

	@Override
	public CompletableFuture<Hover> hover(HoverParams params) {
		URI uri = URI.create(params.getTextDocument().getUri());
		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				HoverProvider provider = new HoverProvider(context.astVisitor);
				return withFallback(() -> provider.provideHover(params.getTextDocument(), params.getPosition()), null);
			}
		});
	}

	@Override
	public CompletableFuture<Either<List<CompletionItem>, CompletionList>> completion(CompletionParams params) {
		TextDocumentIdentifier textDocument = params.getTextDocument();
		Position position = params.getPosition();
		URI uri = URI.create(textDocument.getUri());

		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				String originalSource = null;
				ASTNode offsetNode = context.astVisitor.getNodeAtLineAndColumn(uri, position.getLine(),
						position.getCharacter());
				if (offsetNode == null) {
					originalSource = fileContentsTracker.getContents(uri);
					VersionedTextDocumentIdentifier versionedTextDocument = new VersionedTextDocumentIdentifier(
							textDocument.getUri(), 1);
					int offset = Positions.getOffset(originalSource, position);
					String lineBeforeOffset = originalSource.substring(offset - position.getCharacter(), offset);
					Matcher matcher = PATTERN_CONSTRUCTOR_CALL.matcher(lineBeforeOffset);
					TextDocumentContentChangeEvent changeEvent = null;
					if (matcher.matches()) {
						changeEvent = new TextDocumentContentChangeEvent(new Range(position, position), 0, "a()");
					} else {
						changeEvent = new TextDocumentContentChangeEvent(new Range(position, position), 0, "a");
					}
					DidChangeTextDocumentParams didChangeParams = new DidChangeTextDocumentParams(versionedTextDocument,
							Collections.singletonList(changeEvent));
					// if the offset node is null, there is probably a syntax error.
					// a completion request is usually triggered by the . character, and
					// if there is no property name after the dot, it will cause a syntax
					// error.
					// this hack adds a placeholder property name in the hopes that it
					// will correctly create a PropertyExpression to use for completion.
					// we'll restore the original text after we're done handling the
					// completion request.
					changeAndCompileNow(context, didChangeParams);
				}

				CompletableFuture<Either<List<CompletionItem>, CompletionList>> result = null;
				try {
					CompletionProvider provider = new CompletionProvider(context.astVisitor, context.classGraphScanResult);
					result = withFallback(() -> provider.provideCompletion(params.getTextDocument(), params.getPosition(),
							params.getContext()), Either.forLeft(Collections.emptyList()));
				} finally {
					if (originalSource != null) {
						VersionedTextDocumentIdentifier versionedTextDocument = new VersionedTextDocumentIdentifier(
								textDocument.getUri(), 1);
						TextDocumentContentChangeEvent changeEvent = new TextDocumentContentChangeEvent(null, 0,
								originalSource);
						DidChangeTextDocumentParams didChangeParams = new DidChangeTextDocumentParams(
								versionedTextDocument, Collections.singletonList(changeEvent));
						// restoring the original text does not need to block the
						// response: the next request flushes it if needed
						applyChange(didChangeParams);
					}
				}

				return result;
			}
		});
	}

	@Override
	public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> definition(
			DefinitionParams params) {
		URI uri = URI.create(params.getTextDocument().getUri());
		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				DefinitionProvider provider = new DefinitionProvider(context.astVisitor);
				return withFallback(() -> provider.provideDefinition(params.getTextDocument(), params.getPosition()),
						Either.forLeft(Collections.emptyList()));
			}
		});
	}

	@Override
	public CompletableFuture<SignatureHelp> signatureHelp(SignatureHelpParams params) {
		TextDocumentIdentifier textDocument = params.getTextDocument();
		Position position = params.getPosition();
		URI uri = URI.create(textDocument.getUri());

		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				String originalSource = null;
				ASTNode offsetNode = context.astVisitor.getNodeAtLineAndColumn(uri, position.getLine(),
						position.getCharacter());
				if (offsetNode == null) {
					originalSource = fileContentsTracker.getContents(uri);
					VersionedTextDocumentIdentifier versionedTextDocument = new VersionedTextDocumentIdentifier(
							textDocument.getUri(), 1);
					TextDocumentContentChangeEvent changeEvent = new TextDocumentContentChangeEvent(
							new Range(position, position), 0, ")");
					DidChangeTextDocumentParams didChangeParams = new DidChangeTextDocumentParams(versionedTextDocument,
							Collections.singletonList(changeEvent));
					// if the offset node is null, there is probably a syntax error.
					// a signature help request is usually triggered by the ( character,
					// and if there is no matching ), it will cause a syntax error.
					// this hack adds a placeholder ) character in the hopes that it
					// will correctly create a ArgumentListExpression to use for
					// signature help.
					// we'll restore the original text after we're done handling the
					// signature help request.
					changeAndCompileNow(context, didChangeParams);
				}

				try {
					SignatureHelpProvider provider = new SignatureHelpProvider(context.astVisitor);
					return withFallback(() -> provider.provideSignatureHelp(params.getTextDocument(), params.getPosition()),
							new SignatureHelp(Collections.emptyList(), -1, -1));
				} finally {
					if (originalSource != null) {
						VersionedTextDocumentIdentifier versionedTextDocument = new VersionedTextDocumentIdentifier(
								textDocument.getUri(), 1);
						TextDocumentContentChangeEvent changeEvent = new TextDocumentContentChangeEvent(null, 0,
								originalSource);
						DidChangeTextDocumentParams didChangeParams = new DidChangeTextDocumentParams(
								versionedTextDocument, Collections.singletonList(changeEvent));
						applyChange(didChangeParams);
					}
				}
			}
		});
	}

	@Override
	public CompletableFuture<Either<List<? extends Location>, List<? extends LocationLink>>> typeDefinition(
			TypeDefinitionParams params) {
		URI uri = URI.create(params.getTextDocument().getUri());
		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				TypeDefinitionProvider provider = new TypeDefinitionProvider(context.astVisitor);
				return withFallback(
						() -> provider.provideTypeDefinition(params.getTextDocument(), params.getPosition()),
						Either.forLeft(Collections.emptyList()));
			}
		});
	}

	@Override
	public CompletableFuture<List<? extends Location>> references(ReferenceParams params) {
		URI uri = URI.create(params.getTextDocument().getUri());
		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				ReferenceProvider provider = new ReferenceProvider(context.astVisitor);
				return withFallback(() -> provider.provideReferences(params.getTextDocument(), params.getPosition()),
						Collections.emptyList());
			}
		});
	}

	@Override
	public CompletableFuture<List<Either<SymbolInformation, DocumentSymbol>>> documentSymbol(
			DocumentSymbolParams params) {
		URI uri = URI.create(params.getTextDocument().getUri());
		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				DocumentSymbolProvider provider = new DocumentSymbolProvider(context.astVisitor);
				return provider.provideDocumentSymbols(params.getTextDocument());
			}
		});
	}

	@Override
	public CompletableFuture<List<? extends SymbolInformation>> symbol(WorkspaceSymbolParams params) {
		return request(() -> {
			synchronized (compileLock) {
				// workspace symbols are limited to the module of the last file
				// that was compiled
				ModuleContext context = lastContext;
				if (context != null && context.root != null && pendingCompilations.containsKey(context.root)) {
					cancelPendingCompilation(context.root);
					compileAndVisitAST(context, context.previousContext);
				}
				if (context == null || context.astVisitor == null) {
					return CompletableFuture.completedFuture(Collections.emptyList());
				}
				WorkspaceSymbolProvider provider = new WorkspaceSymbolProvider(context.astVisitor);
				return provider.provideWorkspaceSymbols(params.getQuery());
			}
		});
	}

	@Override
	public CompletableFuture<WorkspaceEdit> rename(RenameParams params) {
		URI uri = URI.create(params.getTextDocument().getUri());
		return request(() -> {
			synchronized (compileLock) {
				ModuleContext context = prepareForRequest(uri);

				RenameProvider provider = new RenameProvider(context.astVisitor, fileContentsTracker);
				return provider.provideRename(params);
			}
		});
	}

	// --- INTERNAL

	/** Queues a notification after the messages that arrived before it. */
	private void notification(Runnable work) {
		requestExecutor.execute(() -> {
			try {
				work.run();
			} catch (Throwable e) {
				System.err.println("Unexpected exception in language server.");
				e.printStackTrace(System.err);
			}
		});
	}

	/**
	 * Queues a request after the messages that arrived before it. The returned
	 * future is the one that lsp4j cancels on $/cancelRequest: a request that
	 * is cancelled while it waits does not run.
	 */
	private <T> CompletableFuture<T> request(Supplier<CompletableFuture<T>> work) {
		CompletableFuture<T> result = new CompletableFuture<>();
		requestExecutor.execute(() -> {
			if (result.isDone()) {
				return;
			}
			try {
				work.get().whenComplete((value, error) -> {
					if (error != null) {
						result.completeExceptionally(error);
					} else {
						result.complete(value);
					}
				});
			} catch (Throwable e) {
				result.completeExceptionally(e);
			}
		});
		return result;
	}

	/**
	 * Types on the classpath are loaded lazily, and a type whose own
	 * dependencies are missing from the classpath fails with
	 * NoClassDefFoundError only when a request looks at it. Answer with an
	 * empty result instead of an error.
	 */
	private static <T> CompletableFuture<T> withFallback(Supplier<CompletableFuture<T>> request, T fallback) {
		try {
			return request.get();
		} catch (NoClassDefFoundError e) {
			System.err.println("Missing class on the classpath: " + e.getMessage());
			return CompletableFuture.completedFuture(fallback);
		}
	}

	private ModuleContext getModuleContext(URI uri) {
		Path moduleRoot = getModuleRoot(uri);
		return moduleContexts.computeIfAbsent(moduleRoot, ModuleContext::new);
	}

	/**
	 * Makes sure that the AST of the module that owns the file is up to date
	 * before a request uses it: runs now a pending debounced compilation of the
	 * module, if any. Must be called while holding the compile lock.
	 */
	private ModuleContext prepareForRequest(URI uri) {
		ModuleContext context = getModuleContext(uri);
		boolean outOfDate = cancelPendingCompilation(context.root) || context.compilationUnit == null
				|| context.astVisitor == null;
		if (context.previousContext != null && !context.previousContext.equals(uri)) {
			// the request is about another file of the module than the last
			// compilation: recompile it so that its AST is complete
			fileContentsTracker.forceChanged(uri);
			outOfDate = true;
		}
		if (outOfDate) {
			compileAndVisitAST(context, uri);
		}
		return context;
	}

	/**
	 * Applies a change and compiles the module right away, for the temporary
	 * edits that completion and signature help make.
	 */
	private void changeAndCompileNow(ModuleContext context, DidChangeTextDocumentParams params) {
		fileContentsTracker.didChange(params);
		URI uri = URI.create(params.getTextDocument().getUri());
		cancelPendingCompilation(context.root);
		compileAndVisitAST(context, uri);
	}

	private void scheduleCompilation(URI uri) {
		synchronized (compileLock) {
			ModuleContext context = getModuleContext(uri);
			cancelPendingCompilation(context.root);
			long delay = compileDebounceMillis;
			if (delay <= 0) {
				compileAndVisitAST(context, uri);
				return;
			}
			final Path moduleRoot = context.root;
			final PendingCompilation pending = new PendingCompilation(uri);
			pendingCompilations.put(moduleRoot, pending);
			// the task cannot run before the lock is released, so the future
			// is always assigned before the task looks at it
			pending.future = getCompileExecutor().schedule(() -> runPendingCompilation(moduleRoot, pending), delay,
					TimeUnit.MILLISECONDS);
		}
	}

	private void runPendingCompilation(Path moduleRoot, PendingCompilation pending) {
		synchronized (compileLock) {
			// a request, or a newer change, may have taken over this
			// compilation while this task was waiting for the lock
			if (pendingCompilations.get(moduleRoot) != pending) {
				return;
			}
			pendingCompilations.remove(moduleRoot);
			try {
				ModuleContext context = moduleContexts.computeIfAbsent(moduleRoot, ModuleContext::new);
				compileAndVisitAST(context, pending.contextURI);
			} catch (Throwable e) {
				System.err.println("Unexpected exception in language server when compiling Groovy.");
				e.printStackTrace(System.err);
			}
		}
	}

	/**
	 * Cancels the pending debounced compilation of a module. Returns true if
	 * there was one, which means that the AST of the module is out of date.
	 */
	private boolean cancelPendingCompilation(Path moduleRoot) {
		PendingCompilation pending = pendingCompilations.remove(moduleRoot);
		if (pending == null) {
			return false;
		}
		if (pending.future != null) {
			pending.future.cancel(false);
		}
		return true;
	}

	private void cancelAllPendingCompilations() {
		for (PendingCompilation pending : pendingCompilations.values()) {
			if (pending.future != null) {
				pending.future.cancel(false);
			}
		}
		pendingCompilations.clear();
	}

	private ScheduledExecutorService getCompileExecutor() {
		if (compileExecutor == null) {
			compileExecutor = Executors.newSingleThreadScheduledExecutor(runnable -> {
				Thread thread = new Thread(runnable, "groovyls-compile");
				thread.setDaemon(true);
				return thread;
			});
		}
		return compileExecutor;
	}

	/**
	 * Recreates the compilation units of the modules that were already
	 * compiled, after the classpath or the modules changed.
	 */
	private void rebuildAllModuleContexts() {
		cancelAllPendingCompilations();
		for (ModuleContext context : moduleContexts.values()) {
			context.compilationUnit = null;
			context.astVisitor = null;
		}
		for (ModuleContext context : new ArrayList<>(moduleContexts.values())) {
			compileAndVisitAST(context, context.previousContext);
			context.previousContext = null;
		}
	}

	private void visitAST(ModuleContext context) {
		if (context.compilationUnit == null) {
			return;
		}
		context.astVisitor = new ASTNodeVisitor();
		context.astVisitor.visitCompilationUnit(context.compilationUnit);
	}

	private void visitAST(ModuleContext context, Set<URI> uris) {
		if (context.astVisitor == null) {
			visitAST(context);
			return;
		}
		if (context.compilationUnit == null) {
			return;
		}
		context.astVisitor.visitCompilationUnit(context.compilationUnit, uris);
	}

	private boolean createOrUpdateCompilationUnit(ModuleContext context, Set<URI> changedUris) {
		GroovyLSCompilationUnit compilationUnit = context.compilationUnit;
		if (compilationUnit != null) {
			File targetDirectory = compilationUnit.getConfiguration().getTargetDirectory();
			if (targetDirectory != null && targetDirectory.exists()) {
				try {
					Files.walk(targetDirectory.toPath()).sorted(Comparator.reverseOrder()).map(Path::toFile)
							.forEach(File::delete);
				} catch (IOException e) {
					System.err.println("Failed to delete target directory: " + targetDirectory.getAbsolutePath());
					context.compilationUnit = null;
					return false;
				}
			}
		}

		GroovyLSCompilationUnit oldCompilationUnit = compilationUnit;
		compilationUnit = compilationUnitFactory.create(workspaceRoot, context.root, fileContentsTracker,
				changedUris);
		context.compilationUnit = compilationUnit;

		if (compilationUnit != null) {
			File targetDirectory = compilationUnit.getConfiguration().getTargetDirectory();
			if (targetDirectory != null && !targetDirectory.exists() && !targetDirectory.mkdirs()) {
				System.err.println("Failed to create target directory: " + targetDirectory.getAbsolutePath());
			}
			GroovyClassLoader newClassLoader = compilationUnit.getClassLoader();
			// each module has its own class loader (its own dependencies): the
			// classes available for completion are scanned once per loader
			if (!newClassLoader.equals(context.classLoader)) {
				context.classLoader = newClassLoader;
				closeScanResult(context);
				try {
					context.classGraphScanResult = new ClassGraph().overrideClassLoaders(newClassLoader)
							.enableClassInfo().enableSystemJarsAndModules().scan();
				} catch (ClassGraphException e) {
					context.classGraphScanResult = null;
				}
			}
		} else {
			context.classLoader = null;
			closeScanResult(context);
		}

		return compilationUnit != null && compilationUnit.equals(oldCompilationUnit);
	}

	/**
	 * Compiles the module with the changes recorded for its files, and updates
	 * its AST. Must be called while holding the compile lock.
	 */
	private void compileAndVisitAST(ModuleContext context, URI contextURI) {
		final Path moduleRoot = context.root;
		Set<URI> changedUris = fileContentsTracker
				.drainChangedURIs(uri -> Objects.equals(getModuleRoot(uri), moduleRoot));
		boolean isSameUnit = createOrUpdateCompilationUnit(context, changedUris);
		compile(context);
		if (isSameUnit) {
			Set<URI> uris = new HashSet<>(changedUris);
			if (contextURI != null) {
				uris.add(contextURI);
			}
			visitAST(context, uris);
		} else {
			visitAST(context);
		}
		context.previousContext = contextURI;
		lastContext = context;
	}

	private void compile(ModuleContext context) {
		GroovyLSCompilationUnit compilationUnit = context.compilationUnit;
		if (compilationUnit == null) {
			return;
		}
		try {
			// AST is completely built after the canonicalization phase
			// for code intelligence, we shouldn't need to go further
			// http://groovy-lang.org/metaprogramming.html#_compilation_phases_guide
			compilationUnit.compile(Phases.CANONICALIZATION);
		} catch (CompilationFailedException e) {
			// ignore
		} catch (GroovyBugError e) {
			System.err.println("Unexpected exception in language server when compiling Groovy.");
			e.printStackTrace(System.err);
		} catch (Exception e) {
			System.err.println("Unexpected exception in language server when compiling Groovy.");
			e.printStackTrace(System.err);
		} catch (LinkageError e) {
			// a class on the classpath depends on a class that is missing
			System.err.println("Missing class on the classpath when compiling Groovy: " + e);
		}
		Set<PublishDiagnosticsParams> diagnostics = handleErrorCollector(context,
				compilationUnit.getErrorCollector());
		if (languageClient != null) {
			diagnostics.stream().forEach(languageClient::publishDiagnostics);
		}
	}

	private Set<PublishDiagnosticsParams> handleErrorCollector(ModuleContext context, ErrorCollector collector) {
		Map<URI, List<Diagnostic>> diagnosticsByFile = new HashMap<>();

		List<? extends Message> errors = collector.getErrors();
		if (errors != null) {
			errors.stream().filter((Object message) -> message instanceof SyntaxErrorMessage)
					.forEach((Object message) -> {
						SyntaxErrorMessage syntaxErrorMessage = (SyntaxErrorMessage) message;
						SyntaxException cause = syntaxErrorMessage.getCause();
						Range range = GroovyLanguageServerUtils.syntaxExceptionToRange(cause);
						if (range == null) {
							// range can't be null in a Diagnostic, so we need
							// a fallback
							range = new Range(new Position(0, 0), new Position(0, 0));
						}
						Diagnostic diagnostic = new Diagnostic();
						diagnostic.setRange(range);
						diagnostic.setSeverity(cause.isFatal() ? DiagnosticSeverity.Error : DiagnosticSeverity.Warning);
						diagnostic.setMessage(cause.getMessage());
						URI uri = Paths.get(cause.getSourceLocator()).toUri();
						diagnosticsByFile.computeIfAbsent(uri, (key) -> new ArrayList<>()).add(diagnostic);
					});
		}

		Set<PublishDiagnosticsParams> result = diagnosticsByFile.entrySet().stream()
				.map(entry -> new PublishDiagnosticsParams(entry.getKey().toString(), entry.getValue()))
				.collect(Collectors.toSet());

		if (context.prevDiagnosticsByFile != null) {
			for (URI key : context.prevDiagnosticsByFile.keySet()) {
				if (!diagnosticsByFile.containsKey(key)) {
					// send an empty list of diagnostics for files that had
					// diagnostics previously or they won't be cleared
					result.add(new PublishDiagnosticsParams(key.toString(), new ArrayList<>()));
				}
			}
		}
		context.prevDiagnosticsByFile = diagnosticsByFile;
		return result;
	}
}
