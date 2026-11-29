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
package net.prominic.groovyls.config;

import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.codehaus.groovy.control.CompilerConfiguration;
import org.codehaus.groovy.control.SourceUnit;

import groovy.lang.GroovyClassLoader;
import net.prominic.groovyls.compiler.control.GroovyLSCompilationUnit;
import net.prominic.groovyls.compiler.control.OutputDirectoriesGroovyClassLoader;
import net.prominic.groovyls.compiler.control.io.StringReaderSourceWithURI;
import net.prominic.groovyls.util.FileContentsTracker;

/**
 * Creates one compilation unit per module of the workspace (see
 * {@link ModuleLocator}). All the units share the same configuration. Each
 * module has its own class loader, whose classpath contains the additional
 * classpath entries, the compiled output directories of every module of the
 * workspace, and the dependencies of the module found by the
 * {@link MavenClasspathResolver}, if any.
 *
 * The dependencies are asked to Maven only when the client didn't send a
 * classpath (the groovy.classpath setting): a client that knows the classpath
 * of the project is trusted.
 */
public class CompilationUnitFactory implements ICompilationUnitFactory {
	private static final String FILE_EXTENSION_GROOVY = ".groovy";
	private static final Path NO_WORKSPACE = Paths.get("");

	/**
	 * Spock's global transformation rewrites the specifications (blocks,
	 * shared fields) into code that doesn't match the source anymore, and the
	 * Spock jar of a project may be built for another Groovy version than the
	 * one of the language server.
	 */
	private static final Set<String> DISABLED_GLOBAL_TRANSFORMATIONS = Collections
			.singleton("org.spockframework.compiler.SpockTransform");

	private Map<Path, GroovyLSCompilationUnit> compilationUnits = new HashMap<>();
	private CompilerConfiguration config;
	private OutputDirectoriesGroovyClassLoader.Index outputIndex;
	private Map<Path, GroovyClassLoader> classLoaders = new HashMap<>();
	private Map<Path, List<Path>> classLoaderJars = new HashMap<>();
	private MavenClasspathResolver mavenClasspathResolver;
	private List<String> additionalClasspathList;
	private Path configWorkspaceRoot;
	private List<Path> moduleRoots;
	private String outputState;
	private long lastOutputStateCheckMillis;
	private long outputStateCheckIntervalMillis = DEFAULT_OUTPUT_STATE_CHECK_INTERVAL_MILLIS;

	/**
	 * How often, at most, the output directories of the modules are checked for
	 * changes (a build or a clean), which reloads the compiled classes.
	 */
	public static final long DEFAULT_OUTPUT_STATE_CHECK_INTERVAL_MILLIS = 2000;

	public CompilationUnitFactory() {
	}

	public List<String> getAdditionalClasspathList() {
		return additionalClasspathList;
	}

	public void setAdditionalClasspathList(List<String> additionalClasspathList) {
		this.additionalClasspathList = additionalClasspathList;
		invalidateCompilationUnit();
	}

	public void invalidateCompilationUnit() {
		compilationUnits.clear();
		config = null;
		clearClassLoaders();
		configWorkspaceRoot = null;
		moduleRoots = null;
		outputState = null;
	}

	private void clearClassLoaders() {
		outputIndex = null;
		classLoaders.clear();
		classLoaderJars.clear();
	}

	/**
	 * Sets the resolver of the dependencies of Maven modules, or null to use
	 * only the configured classpath.
	 */
	public void setMavenClasspathResolver(MavenClasspathResolver mavenClasspathResolver) {
		this.mavenClasspathResolver = mavenClasspathResolver;
	}

	public MavenClasspathResolver getMavenClasspathResolver() {
		return mavenClasspathResolver;
	}

	private List<Path> getModuleJars(Path workspaceRoot, Path moduleRoot) {
		if (mavenClasspathResolver == null || moduleRoot == null
				|| (additionalClasspathList != null && !additionalClasspathList.isEmpty())) {
			return Collections.emptyList();
		}
		return mavenClasspathResolver.getClasspath(workspaceRoot, moduleRoot);
	}

	/**
	 * Returns the class loader of a module, which is created again when the
	 * jars of the module changed.
	 */
	private GroovyClassLoader getClassLoader(Path workspaceRoot, Path moduleRoot, Path unitKey) {
		List<Path> jars = getModuleJars(workspaceRoot, moduleRoot);
		GroovyClassLoader result = classLoaders.get(unitKey);
		if (result != null && jars.equals(classLoaderJars.get(unitKey))) {
			return result;
		}
		if (outputIndex == null) {
			outputIndex = new OutputDirectoriesGroovyClassLoader.Index(getModuleOutputDirectories());
		}
		result = new OutputDirectoriesGroovyClassLoader(ClassLoader.getSystemClassLoader().getParent(), config,
				outputIndex, jars);
		classLoaders.put(unitKey, result);
		classLoaderJars.put(unitKey, jars);
		// the unit was built with the classes of the old class loader
		compilationUnits.remove(unitKey);
		return result;
	}

	public void setOutputStateCheckIntervalMillis(long millis) {
		outputStateCheckIntervalMillis = millis;
	}

	/**
	 * True when the compiled output of a module was built or cleaned since the
	 * class loader was created. Checked at most once per interval.
	 */
	private boolean hasOutputStateChanged() {
		long now = System.currentTimeMillis();
		if (now - lastOutputStateCheckMillis < outputStateCheckIntervalMillis) {
			return false;
		}
		lastOutputStateCheckMillis = now;
		return !Objects.equals(outputState, computeOutputState());
	}

	private String computeOutputState() {
		StringBuilder result = new StringBuilder();
		for (Path moduleRoot : moduleRoots) {
			for (Path file : ModuleLocator.getOutputStateFiles(moduleRoot)) {
				long lastModified = -1;
				try {
					lastModified = Files.getLastModifiedTime(file).toMillis();
				} catch (IOException e) {
					// doesn't exist
				}
				result.append(file).append('=').append(lastModified).append('\n');
			}
		}
		return result.toString();
	}

	private List<Path> getModuleOutputDirectories() {
		List<Path> result = new ArrayList<>();
		for (Path moduleRoot : moduleRoots) {
			result.addAll(ModuleLocator.getOutputDirectories(moduleRoot));
		}
		return result;
	}

	public GroovyLSCompilationUnit create(Path workspaceRoot, Path moduleRoot, FileContentsTracker fileContentsTracker,
			Set<URI> changedUris) {
		if (config != null && !Objects.equals(configWorkspaceRoot, workspaceRoot)) {
			invalidateCompilationUnit();
		}
		if (config == null) {
			configWorkspaceRoot = workspaceRoot;
			config = getConfiguration(workspaceRoot);
		}

		if (moduleRoots == null) {
			moduleRoots = ModuleLocator.findAllModuleRoots(workspaceRoot);
		}
		if (outputIndex != null && hasOutputStateChanged()) {
			// a module was built or cleaned: its classes must be loaded again,
			// so the units built with the old class loaders are dropped
			compilationUnits.clear();
			clearClassLoaders();
		}
		if (outputIndex == null) {
			outputState = computeOutputState();
			lastOutputStateCheckMillis = System.currentTimeMillis();
		}

		Path sourceRoot = moduleRoot != null ? moduleRoot : workspaceRoot;
		Path unitKey = sourceRoot != null ? sourceRoot : NO_WORKSPACE;
		GroovyClassLoader classLoader = getClassLoader(workspaceRoot, moduleRoot, unitKey);
		GroovyLSCompilationUnit compilationUnit = compilationUnits.get(unitKey);
		if (compilationUnit == null) {
			compilationUnit = new GroovyLSCompilationUnit(config, null, classLoader);
			compilationUnits.put(unitKey, compilationUnit);
			// we don't care about changed URIs if there's no compilation unit yet
			changedUris = null;
		} else {
			compilationUnit.setClassLoader(classLoader);
			final Set<URI> urisToRemove = changedUris != null ? changedUris : Collections.emptySet();
			List<SourceUnit> sourcesToRemove = new ArrayList<>();
			compilationUnit.iterator().forEachRemaining(sourceUnit -> {
				URI uri = sourceUnit.getSource().getURI();
				if (urisToRemove.contains(uri)) {
					sourcesToRemove.add(sourceUnit);
				}
			});
			// if an URI has changed, we remove it from the compilation unit so
			// that a new version can be built from the updated source file
			compilationUnit.removeSources(sourcesToRemove);
		}

		if (sourceRoot != null) {
			if (changedUris == null) {
				addDirectoryToCompilationUnit(sourceRoot, compilationUnit, fileContentsTracker, null);
			} else {
				// only the changed files need to be added again: no need to
				// walk the whole module on every change
				addChangedFilesToCompilationUnit(sourceRoot, compilationUnit, fileContentsTracker, changedUris);
			}
		} else {
			final Set<URI> urisToAdd = changedUris;
			final GroovyLSCompilationUnit unit = compilationUnit;
			fileContentsTracker.getOpenURIs().forEach(uri -> {
				// if we're only tracking changes, skip all files that haven't
				// actually changed
				if (urisToAdd != null && !urisToAdd.contains(uri)) {
					return;
				}
				String contents = fileContentsTracker.getContents(uri);
				addOpenFileToCompilationUnit(uri, contents, unit);
			});
		}

		return compilationUnit;
	}

	protected CompilerConfiguration getConfiguration() {
		return getConfiguration(null);
	}

	protected CompilerConfiguration getConfiguration(Path workspaceRoot) {
		CompilerConfiguration config = new CompilerConfiguration();

		Map<String, Boolean> optimizationOptions = new HashMap<>();
		optimizationOptions.put(CompilerConfiguration.GROOVYDOC, true);
		config.setOptimizationOptions(optimizationOptions);
		config.setDisabledGlobalASTTransformations(new HashSet<>(DISABLED_GLOBAL_TRANSFORMATIONS));

		List<String> classpathList = new ArrayList<>();
		getClasspathList(classpathList);
		// the compiled output of the modules is not in this list: the class
		// loader indexes it (see OutputDirectoriesGroovyClassLoader)
		config.setClasspathList(classpathList);

		return config;
	}

	protected void getClasspathList(List<String> result) {
		if (additionalClasspathList == null) {
			return;
		}

		for (String entry : additionalClasspathList) {
			boolean mustBeDirectory = false;
			if (entry.endsWith("*")) {
				entry = entry.substring(0, entry.length() - 1);
				mustBeDirectory = true;
			}

			File file = new File(entry);
			if (!file.exists()) {
				continue;
			}
			if (file.isDirectory()) {
				for (File child : file.listFiles()) {
					if (!child.getName().endsWith(".jar") || !child.isFile()) {
						continue;
					}
					result.add(child.getPath());
				}
			} else if (!mustBeDirectory && file.isFile()) {
				if (file.getName().endsWith(".jar")) {
					result.add(entry);
				}
			}
		}
	}

	protected void addDirectoryToCompilationUnit(Path dirPath, GroovyLSCompilationUnit compilationUnit,
			FileContentsTracker fileContentsTracker, Set<URI> changedUris) {
		try {
			if (Files.exists(dirPath)) {
				final Path rootDir = dirPath;
				Files.walkFileTree(dirPath, new SimpleFileVisitor<Path>() {
					@Override
					public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
						if (dir.equals(rootDir)) {
							return FileVisitResult.CONTINUE;
						}
						// build output is not source, and the sources of a
						// nested module belong to the unit of that module
						if (ModuleLocator.isIgnoredDirectory(dir) || ModuleLocator.isModuleRoot(dir)) {
							return FileVisitResult.SKIP_SUBTREE;
						}
						return FileVisitResult.CONTINUE;
					}

					@Override
					public FileVisitResult visitFile(Path filePath, BasicFileAttributes attrs) {
						if (!filePath.toString().endsWith(FILE_EXTENSION_GROOVY)) {
							return FileVisitResult.CONTINUE;
						}
						URI fileURI = filePath.toUri();
						if (!fileContentsTracker.isOpen(fileURI)) {
							File file = filePath.toFile();
							if (file.isFile()) {
								if (changedUris == null || changedUris.contains(fileURI)) {
									compilationUnit.addSource(file);
								}
							}
						}
						return FileVisitResult.CONTINUE;
					}

					@Override
					public FileVisitResult visitFileFailed(Path file, IOException exc) {
						return FileVisitResult.CONTINUE;
					}
				});
			}

		} catch (IOException e) {
			System.err.println("Failed to walk directory for source files: " + dirPath);
		}
		fileContentsTracker.getOpenURIs().forEach(uri -> {
			if (!isInModule(dirPath, uri)) {
				return;
			}
			if (changedUris != null && !changedUris.contains(uri)) {
				return;
			}
			String contents = fileContentsTracker.getContents(uri);
			addOpenFileToCompilationUnit(uri, contents, compilationUnit);
		});
	}

	protected void addChangedFilesToCompilationUnit(Path moduleRoot, GroovyLSCompilationUnit compilationUnit,
			FileContentsTracker fileContentsTracker, Set<URI> changedUris) {
		for (URI uri : changedUris) {
			if (!isInModule(moduleRoot, uri)) {
				continue;
			}
			if (fileContentsTracker.isOpen(uri)) {
				String contents = fileContentsTracker.getContents(uri);
				addOpenFileToCompilationUnit(uri, contents, compilationUnit);
				continue;
			}
			Path filePath = Paths.get(uri);
			if (filePath.toString().endsWith(FILE_EXTENSION_GROOVY) && Files.isRegularFile(filePath)
					&& !isInIgnoredDirectory(moduleRoot, filePath)) {
				compilationUnit.addSource(filePath.toFile());
			}
		}
	}

	/**
	 * Returns true when the file belongs to the module: it is inside the module
	 * root and not inside a nested module.
	 */
	protected boolean isInModule(Path moduleRoot, URI uri) {
		Path path;
		try {
			path = Paths.get(uri).toAbsolutePath().normalize();
		} catch (IllegalArgumentException | FileSystemNotFoundException e) {
			return false;
		}
		Path root = moduleRoot.toAbsolutePath().normalize();
		if (!path.startsWith(root)) {
			return false;
		}
		for (Path dir = path.getParent(); dir != null && !dir.equals(root); dir = dir.getParent()) {
			if (ModuleLocator.isModuleRoot(dir)) {
				return false;
			}
		}
		return true;
	}

	private boolean isInIgnoredDirectory(Path moduleRoot, Path filePath) {
		Path root = moduleRoot.toAbsolutePath().normalize();
		for (Path dir = filePath.toAbsolutePath().normalize().getParent(); dir != null
				&& !dir.equals(root); dir = dir.getParent()) {
			if (ModuleLocator.isIgnoredDirectory(dir)) {
				return true;
			}
		}
		return false;
	}

	protected void addOpenFileToCompilationUnit(URI uri, String contents, GroovyLSCompilationUnit compilationUnit) {
		Path filePath = Paths.get(uri);
		SourceUnit sourceUnit = new SourceUnit(filePath.toString(),
				new StringReaderSourceWithURI(contents, uri, compilationUnit.getConfiguration()),
				compilationUnit.getConfiguration(), compilationUnit.getClassLoader(),
				compilationUnit.getErrorCollector());
		compilationUnit.addSource(sourceUnit);
	}
}
