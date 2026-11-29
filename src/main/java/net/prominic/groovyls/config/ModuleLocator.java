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

import java.io.IOException;
import java.net.URI;
import java.nio.file.DirectoryStream;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Finds the build modules (Maven or Gradle) of a workspace, so that a file is
 * compiled together with the other sources of its own module only, instead of
 * with every source file of the workspace.
 *
 * A module root is a directory that contains a build file (pom.xml,
 * build.gradle or build.gradle.kts) and a src directory.
 */
public final class ModuleLocator {
	private static final String[] BUILD_FILES = { "pom.xml", "build.gradle", "build.gradle.kts" };
	private static final String SRC_DIR = "src";

	private ModuleLocator() {
	}

	public static boolean isModuleRoot(Path dir) {
		if (dir == null || !Files.isDirectory(dir.resolve(SRC_DIR))) {
			return false;
		}
		for (String buildFile : BUILD_FILES) {
			if (Files.isRegularFile(dir.resolve(buildFile))) {
				return true;
			}
		}
		return false;
	}

	public static boolean isMavenModule(Path dir) {
		return Files.isRegularFile(dir.resolve("pom.xml"));
	}

	public static boolean isGradleModule(Path dir) {
		return Files.isRegularFile(dir.resolve("build.gradle")) || Files.isRegularFile(dir.resolve("build.gradle.kts"));
	}

	/**
	 * Returns the root of the module that owns the given file: the nearest
	 * ancestor directory, inside the workspace root, that is a module root.
	 * Falls back to the workspace root when no module is found or when the file
	 * is outside of the workspace. Returns null when the workspace root is null.
	 */
	public static Path findModuleRoot(Path workspaceRoot, URI fileUri) {
		if (workspaceRoot == null || fileUri == null) {
			return workspaceRoot;
		}
		Path file;
		try {
			file = Paths.get(fileUri);
		} catch (IllegalArgumentException | java.nio.file.FileSystemNotFoundException e) {
			return workspaceRoot;
		}
		return findModuleRoot(workspaceRoot, file);
	}

	public static Path findModuleRoot(Path workspaceRoot, Path file) {
		if (workspaceRoot == null || file == null) {
			return workspaceRoot;
		}
		Path root = normalize(workspaceRoot);
		Path normalizedFile = normalize(file);
		if (!normalizedFile.startsWith(root)) {
			return workspaceRoot;
		}
		for (Path dir = normalizedFile.getParent(); dir != null && dir.startsWith(root); dir = dir.getParent()) {
			if (dir.equals(root)) {
				break;
			}
			if (isModuleRoot(dir)) {
				return dir;
			}
		}
		// keep the workspace root as given: the URIs of the files found by
		// walking it must match the URIs of the open files
		return workspaceRoot;
	}

	/**
	 * Returns every module root inside the workspace root (the workspace root
	 * included, if it is a module itself).
	 */
	public static List<Path> findAllModuleRoots(Path workspaceRoot) {
		if (workspaceRoot == null || !Files.isDirectory(workspaceRoot)) {
			return Collections.emptyList();
		}
		final List<Path> result = new ArrayList<>();
		try {
			Files.walkFileTree(normalize(workspaceRoot), new SimpleFileVisitor<Path>() {
				@Override
				public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) {
					if (isIgnoredDirectory(dir)) {
						return FileVisitResult.SKIP_SUBTREE;
					}
					if (isModuleRoot(dir)) {
						result.add(dir);
					}
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) {
					return FileVisitResult.CONTINUE;
				}

				@Override
				public FileVisitResult visitFileFailed(Path file, IOException exc) {
					return FileVisitResult.CONTINUE;
				}
			});
		} catch (IOException e) {
			System.err.println("Failed to walk workspace for modules: " + workspaceRoot);
		}
		return result;
	}

	/**
	 * Returns the existing compiled output directories of a module:
	 * target/classes and target/test-classes for Maven, build/classes/LANG/SET
	 * for Gradle.
	 */
	public static List<Path> getOutputDirectories(Path moduleRoot) {
		List<Path> result = new ArrayList<>();
		if (moduleRoot == null) {
			return result;
		}
		for (String name : new String[] { "target/classes", "target/test-classes" }) {
			Path dir = moduleRoot.resolve(name);
			if (Files.isDirectory(dir)) {
				result.add(dir);
			}
		}
		Path gradleClasses = moduleRoot.resolve("build").resolve("classes");
		if (Files.isDirectory(gradleClasses)) {
			for (Path languageDir : listDirectories(gradleClasses)) {
				result.addAll(listDirectories(languageDir));
			}
		}
		return result;
	}

	/**
	 * Returns the files and directories whose modification time changes when
	 * the module is built or cleaned: the output directories and the
	 * bookkeeping files the Maven compiler plugin rewrites on each compilation.
	 * They may not exist.
	 */
	public static List<Path> getOutputStateFiles(Path moduleRoot) {
		List<Path> result = new ArrayList<>();
		if (moduleRoot == null) {
			return result;
		}
		Path target = moduleRoot.resolve("target");
		result.add(target);
		result.add(target.resolve("classes"));
		result.add(target.resolve("test-classes"));
		Path mavenStatus = target.resolve("maven-status").resolve("maven-compiler-plugin");
		result.add(mavenStatus.resolve("compile").resolve("default-compile").resolve("inputFiles.lst"));
		result.add(mavenStatus.resolve("testCompile").resolve("default-testCompile").resolve("inputFiles.lst"));
		Path gradleClasses = moduleRoot.resolve("build").resolve("classes");
		result.add(gradleClasses);
		if (Files.isDirectory(gradleClasses)) {
			for (Path languageDir : listDirectories(gradleClasses)) {
				result.add(languageDir);
				result.addAll(listDirectories(languageDir));
			}
		}
		return result;
	}

	/**
	 * Returns true when the given directory, found while walking the sources of
	 * a module, must not be walked: build output, version control and tooling
	 * folders.
	 */
	public static boolean isIgnoredDirectory(Path dir) {
		Path fileName = dir.getFileName();
		if (fileName == null) {
			return false;
		}
		String name = fileName.toString();
		if (name.startsWith(".") && name.length() > 1) {
			return true;
		}
		if ("node_modules".equals(name)) {
			return true;
		}
		Path parent = dir.getParent();
		if (parent == null) {
			return false;
		}
		if ("target".equals(name) && isMavenModule(parent)) {
			return true;
		}
		if ("build".equals(name) && isGradleModule(parent)) {
			return true;
		}
		return false;
	}

	private static List<Path> listDirectories(Path dir) {
		List<Path> result = new ArrayList<>();
		try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir)) {
			for (Path child : stream) {
				if (Files.isDirectory(child)) {
					result.add(child);
				}
			}
		} catch (IOException e) {
			// ignore
		}
		Collections.sort(result);
		return result;
	}

	private static Path normalize(Path path) {
		return path.toAbsolutePath().normalize();
	}
}
