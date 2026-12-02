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
package net.prominic.groovyls.config;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.regex.Pattern;

/**
 * Finds the jars that a Maven module depends on, with
 * {@code mvn dependency:build-classpath}, in the background.
 *
 * The result is cached on disk (in the temporary directory, never in the
 * project), keyed by the pom.xml files of the module and of its parents up to
 * the workspace root: it is computed again only when one of them changes.
 * While Maven runs, the previous result (or nothing) is used, and the listener
 * is told when a new result is ready.
 *
 * The Maven wrapper (mvnw) of the module or of a parent folder is used when
 * there is one, otherwise the command in the GROOVYLS_MAVEN environment
 * variable, otherwise mvn from the PATH.
 */
public class MavenClasspathResolver {
	private static final String POM = "pom.xml";
	private static final long TIMEOUT_MINUTES = 10;
	private static final boolean WINDOWS = File.separatorChar == '\\';

	private static class Entry {
		final String signature;
		final List<Path> jars;

		Entry(String signature, List<Path> jars) {
			this.signature = signature;
			this.jars = jars;
		}
	}

	private final Path cacheDirectory;
	private final Map<Path, Entry> entries = new ConcurrentHashMap<>();
	private final Set<Path> running = ConcurrentHashMap.newKeySet();
	private ExecutorService executor;
	private volatile Consumer<Path> listener;

	public MavenClasspathResolver() {
		this(Paths.get(System.getProperty("java.io.tmpdir"), "groovyls-maven-classpath"));
	}

	public MavenClasspathResolver(Path cacheDirectory) {
		this.cacheDirectory = cacheDirectory;
	}

	/**
	 * Called with the root of a module when its classpath changed.
	 */
	public void setListener(Consumer<Path> listener) {
		this.listener = listener;
	}

	/**
	 * Returns the jars of the module as known now, and starts Maven in the
	 * background when they are unknown or out of date. Returns an empty list
	 * for a module that is not a Maven module.
	 */
	public List<Path> getClasspath(Path workspaceRoot, Path moduleRoot) {
		if (moduleRoot == null || !Files.isRegularFile(moduleRoot.resolve(POM))) {
			return Collections.emptyList();
		}
		Path key = moduleRoot.toAbsolutePath().normalize();
		String signature = computeSignature(workspaceRoot, key);
		Entry entry = entries.get(key);
		if (entry != null && entry.signature.equals(signature)) {
			return entry.jars;
		}
		Entry cached = readCache(key, signature);
		if (cached != null) {
			entries.put(key, cached);
			return cached.jars;
		}
		schedule(workspaceRoot, key, signature);
		return entry != null ? entry.jars : Collections.emptyList();
	}

	/**
	 * The pom.xml files of the module and of its parent folders up to the
	 * workspace root, with their size and modification time.
	 */
	private String computeSignature(Path workspaceRoot, Path moduleRoot) {
		StringBuilder result = new StringBuilder();
		Path root = workspaceRoot != null ? workspaceRoot.toAbsolutePath().normalize() : moduleRoot;
		for (Path dir = moduleRoot; dir != null; dir = dir.getParent()) {
			Path pom = dir.resolve(POM);
			try {
				result.append(pom).append('=').append(Files.size(pom)).append(',')
						.append(Files.getLastModifiedTime(pom).toMillis()).append('\n');
			} catch (IOException e) {
				// no pom.xml in this folder
			}
			if (dir.equals(root) || !dir.startsWith(root)) {
				break;
			}
		}
		return hash(result.toString());
	}

	private synchronized void schedule(Path workspaceRoot, Path moduleRoot, String signature) {
		if (!running.add(moduleRoot)) {
			return;
		}
		if (executor == null) {
			executor = Executors.newSingleThreadExecutor(runnable -> {
				Thread thread = new Thread(runnable, "groovyls-maven");
				thread.setDaemon(true);
				return thread;
			});
		}
		executor.execute(() -> {
			try {
				resolve(workspaceRoot, moduleRoot, signature);
			} catch (Throwable e) {
				System.err.println("Failed to get the Maven classpath of " + moduleRoot + ": " + e);
			} finally {
				running.remove(moduleRoot);
			}
		});
	}

	private void resolve(Path workspaceRoot, Path moduleRoot, String signature) throws IOException {
		Files.createDirectories(cacheDirectory);
		String name = hash(moduleRoot.toString());
		Path outputFile = cacheDirectory.resolve(name + ".out");
		Path logFile = cacheDirectory.resolve(name + ".log");
		Files.deleteIfExists(outputFile);
		List<Path> jars = null;
		if (runMaven(workspaceRoot, moduleRoot, outputFile, logFile) && Files.isRegularFile(outputFile)) {
			jars = parseClasspath(new String(Files.readAllBytes(outputFile), StandardCharsets.UTF_8));
			writeCache(moduleRoot, signature, jars);
		} else {
			System.err.println("Failed to get the Maven classpath of " + moduleRoot + ", see " + logFile);
		}
		Entry previous = entries.get(moduleRoot);
		// after a failure, keep the previous jars, and don't run Maven again
		// until a pom.xml changes
		List<Path> newJars = jars != null ? jars
				: previous != null ? previous.jars : Collections.<Path>emptyList();
		entries.put(moduleRoot, new Entry(signature, newJars));
		Consumer<Path> currentListener = listener;
		if (currentListener != null && (previous == null || !previous.jars.equals(newJars)) && !newJars.isEmpty()) {
			currentListener.accept(moduleRoot);
		}
	}

	/**
	 * Runs Maven to write the classpath of the module to the output file.
	 * Returns false when it failed.
	 */
	protected boolean runMaven(Path workspaceRoot, Path moduleRoot, Path outputFile, Path logFile) {
		List<String> command = new ArrayList<>(getMavenCommand(workspaceRoot, moduleRoot));
		command.addAll(Arrays.asList("-B", "-q", "dependency:build-classpath",
				"-Dmdep.outputFile=" + outputFile.toAbsolutePath(), "-Dmdep.pathSeparator=" + File.pathSeparator));
		ProcessBuilder builder = new ProcessBuilder(command);
		builder.directory(moduleRoot.toFile());
		// the standard output of the language server is the protocol channel:
		// Maven must never write there
		builder.redirectErrorStream(true);
		builder.redirectOutput(logFile.toFile());
		builder.redirectInput(ProcessBuilder.Redirect.from(new File(WINDOWS ? "NUL" : "/dev/null")));
		try {
			Process process = builder.start();
			if (!process.waitFor(TIMEOUT_MINUTES, TimeUnit.MINUTES)) {
				process.destroyForcibly();
				return false;
			}
			return process.exitValue() == 0;
		} catch (IOException e) {
			return false;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			return false;
		}
	}

	static List<String> getMavenCommand(Path workspaceRoot, Path moduleRoot) {
		Path root = workspaceRoot != null ? workspaceRoot.toAbsolutePath().normalize() : moduleRoot;
		String wrapper = WINDOWS ? "mvnw.cmd" : "mvnw";
		for (Path dir = moduleRoot; dir != null && dir.startsWith(root); dir = dir.getParent()) {
			Path file = dir.resolve(wrapper);
			if (Files.isRegularFile(file)) {
				return Collections.singletonList(file.toString());
			}
		}
		String command = System.getenv("GROOVYLS_MAVEN");
		if (command != null && !command.trim().isEmpty()) {
			return Collections.singletonList(command.trim());
		}
		return Collections.singletonList(WINDOWS ? "mvn.cmd" : "mvn");
	}

	static List<Path> parseClasspath(String classpath) {
		List<Path> result = new ArrayList<>();
		for (String entry : classpath.trim().split(Pattern.quote(File.pathSeparator))) {
			entry = entry.trim();
			if (entry.isEmpty()) {
				continue;
			}
			Path path = Paths.get(entry);
			if (Files.exists(path)) {
				result.add(path);
			}
		}
		return Collections.unmodifiableList(result);
	}

	private Path getCacheFile(Path moduleRoot) {
		return cacheDirectory.resolve(hash(moduleRoot.toString()) + ".classpath");
	}

	private Entry readCache(Path moduleRoot, String signature) {
		Path cacheFile = getCacheFile(moduleRoot);
		if (!Files.isRegularFile(cacheFile)) {
			return null;
		}
		try {
			List<String> lines = Files.readAllLines(cacheFile, StandardCharsets.UTF_8);
			// first line: signature, second line: module
			if (lines.size() < 2 || !lines.get(0).equals(signature)
					|| !lines.get(1).equals(moduleRoot.toString())) {
				return null;
			}
			List<Path> jars = new ArrayList<>();
			for (String line : lines.subList(2, lines.size())) {
				Path jar = Paths.get(line);
				if (!Files.exists(jar)) {
					// the local repository changed: ask Maven again
					return null;
				}
				jars.add(jar);
			}
			return new Entry(signature, Collections.unmodifiableList(jars));
		} catch (IOException | RuntimeException e) {
			return null;
		}
	}

	private void writeCache(Path moduleRoot, String signature, List<Path> jars) {
		List<String> lines = new ArrayList<>();
		lines.add(signature);
		lines.add(moduleRoot.toString());
		for (Path jar : jars) {
			lines.add(jar.toString());
		}
		try {
			Files.write(getCacheFile(moduleRoot), lines, StandardCharsets.UTF_8);
		} catch (IOException e) {
			System.err.println("Failed to write the Maven classpath cache of " + moduleRoot);
		}
	}

	private static String hash(String text) {
		try {
			byte[] digest = MessageDigest.getInstance("SHA-1").digest(text.getBytes(StandardCharsets.UTF_8));
			StringBuilder result = new StringBuilder();
			for (byte b : digest) {
				result.append(String.format("%02x", b));
			}
			return result.toString();
		} catch (NoSuchAlgorithmException e) {
			return Integer.toHexString(Objects.hashCode(text));
		}
	}
}
