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
package net.prominic.groovyls.compiler.control;

import java.io.IOException;
import java.net.MalformedURLException;
import java.net.URI;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.codehaus.groovy.control.CompilerConfiguration;

import groovy.lang.GroovyClassLoader;

/**
 * A class loader for the compiled output directories of the modules of a
 * workspace (target/classes, build/classes/...), on top of the jars of the
 * configuration classpath and of the jars of a module.
 *
 * Putting dozens of directories on a URLClassLoader makes every failed lookup
 * check the file system once per directory, and the compiler looks up many
 * names that don't exist (every candidate package of every unresolved name).
 * This loader looks up the directories in an index of their files, so that a
 * lookup is a map access.
 *
 * The index is a snapshot: create a new loader when the directories change.
 */
public class OutputDirectoriesGroovyClassLoader extends GroovyClassLoader {
	/**
	 * The files of a list of output directories. It can be shared by the class
	 * loaders of several modules.
	 */
	public static class Index {
		private final List<Path> outputDirectories;
		private final Map<String, Path> files = new HashMap<>();
		private final Map<String, Long> lastModifiedTimes = new HashMap<>();

		public Index(List<Path> outputDirectories) {
			this.outputDirectories = Collections.unmodifiableList(new ArrayList<>(outputDirectories));
			for (Path outputDirectory : this.outputDirectories) {
				indexDirectory(outputDirectory);
			}
		}

		public List<Path> getOutputDirectories() {
			return outputDirectories;
		}

		private void indexDirectory(Path root) {
			if (!Files.isDirectory(root)) {
				return;
			}
			try {
				Files.walkFileTree(root, new SimpleFileVisitor<Path>() {
					@Override
					public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
						if (attrs.isRegularFile()) {
							String name = root.relativize(file).toString().replace('\\', '/');
							// the first directory wins, like on a classpath
							if (files.putIfAbsent(name, file) == null) {
								lastModifiedTimes.put(name, attrs.lastModifiedTime().toMillis());
							}
						}
						return FileVisitResult.CONTINUE;
					}

					@Override
					public FileVisitResult visitFileFailed(Path file, IOException exc) {
						return FileVisitResult.CONTINUE;
					}
				});
			} catch (IOException e) {
				System.err.println("Failed to index output directory: " + root);
			}
		}
	}

	// not final: getURLs() is called by the super constructor, before it is set
	private Index index;

	public OutputDirectoriesGroovyClassLoader(ClassLoader parent, CompilerConfiguration config,
			List<Path> outputDirectories) {
		this(parent, config, new Index(outputDirectories), Collections.emptyList());
	}

	/**
	 * @param jars more jars for this loader only, after the ones of the
	 *             configuration (for example the dependencies of a module)
	 */
	public OutputDirectoriesGroovyClassLoader(ClassLoader parent, CompilerConfiguration config, Index index,
			List<Path> jars) {
		super(parent, config, true);
		this.index = index;
		for (Path jar : jars) {
			try {
				addURL(jar.toUri().toURL());
			} catch (MalformedURLException e) {
				// skip it
			}
		}
	}

	public List<Path> getOutputDirectories() {
		return index.getOutputDirectories();
	}

	@Override
	protected Class<?> findClass(String name) throws ClassNotFoundException {
		Path file = index.files.get(name.replace('.', '/') + ".class");
		if (file != null) {
			byte[] bytes = null;
			try {
				bytes = Files.readAllBytes(file);
			} catch (IOException e) {
				// deleted since it was indexed
			}
			if (bytes != null) {
				return defineClass(name, bytes, 0, bytes.length);
			}
		}
		return super.findClass(name);
	}

	@Override
	public URL findResource(String name) {
		URL url = findIndexedResource(name);
		if (url != null) {
			return url;
		}
		return super.findResource(name);
	}

	@Override
	public Enumeration<URL> findResources(String name) throws IOException {
		List<URL> result = new ArrayList<>();
		URL url = findIndexedResource(name);
		if (url != null) {
			result.add(url);
		}
		result.addAll(Collections.list(super.findResources(name)));
		return Collections.enumeration(result);
	}

	/**
	 * The URLs of the jars and of the output directories, so that tools that
	 * scan a URLClassLoader (ClassGraph) see the output directories too.
	 */
	@Override
	public URL[] getURLs() {
		List<URL> result = new ArrayList<>();
		Collections.addAll(result, super.getURLs());
		if (index == null) {
			return result.toArray(new URL[0]);
		}
		for (Path outputDirectory : index.getOutputDirectories()) {
			try {
				result.add(outputDirectory.toUri().toURL());
			} catch (MalformedURLException e) {
				// skip it
			}
		}
		return result.toArray(new URL[0]);
	}

	private URL findIndexedResource(String name) {
		String key = name.startsWith("/") ? name.substring(1) : name;
		Path file = index.files.get(key);
		if (file == null || !Files.isRegularFile(file)) {
			return null;
		}
		try {
			URI uri = file.toUri();
			// Groovy caches the class files it reads (AsmDecompiler) by URL,
			// forever: the modification time in the URL makes a rebuilt class
			// file a different entry. Opening the URL ignores the fragment.
			return new URI(uri.getScheme(), uri.getSchemeSpecificPart(),
					String.valueOf(index.lastModifiedTimes.get(key))).toURL();
		} catch (MalformedURLException | URISyntaxException e) {
			return null;
		}
	}
}
