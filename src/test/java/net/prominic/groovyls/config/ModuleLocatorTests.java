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
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;

import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ModuleLocatorTests {
	@TempDir
	Path tempDir;

	private Path root;

	@BeforeEach
	void setup() throws IOException {
		// root: aggregator pom without sources
		root = tempDir.resolve("workspace").toAbsolutePath().normalize();
		touch(root.resolve("pom.xml"));
		touch(root.resolve("scripts/Loose.groovy"));
		// maven module with compiled output
		touch(root.resolve("mod-a/pom.xml"));
		touch(root.resolve("mod-a/src/test/groovy/a/ASpec.groovy"));
		Files.createDirectories(root.resolve("mod-a/target/classes"));
		Files.createDirectories(root.resolve("mod-a/target/test-classes"));
		touch(root.resolve("mod-a/target/generated/Copy.groovy"));
		// gradle module with compiled output
		touch(root.resolve("mod-b/build.gradle"));
		touch(root.resolve("mod-b/src/main/groovy/b/B.groovy"));
		Files.createDirectories(root.resolve("mod-b/build/classes/groovy/main"));
		Files.createDirectories(root.resolve("mod-b/build/classes/java/test"));
		// nested modules
		touch(root.resolve("group/pom.xml"));
		touch(root.resolve("group/child/pom.xml"));
		touch(root.resolve("group/child/src/main/groovy/c/C.groovy"));
		// a pom without sources is not a module
		touch(root.resolve("docs/pom.xml"));
		touch(root.resolve("docs/Doc.groovy"));
	}

	@Test
	void testFindModuleRootOfFileInMavenModule() {
		Path file = root.resolve("mod-a/src/test/groovy/a/ASpec.groovy");
		Assertions.assertEquals(root.resolve("mod-a"), ModuleLocator.findModuleRoot(root, file));
		Assertions.assertEquals(root.resolve("mod-a"), ModuleLocator.findModuleRoot(root, file.toUri()));
	}

	@Test
	void testFindModuleRootOfFileInGradleModule() {
		Path file = root.resolve("mod-b/src/main/groovy/b/B.groovy");
		Assertions.assertEquals(root.resolve("mod-b"), ModuleLocator.findModuleRoot(root, file));
	}

	@Test
	void testFindModuleRootOfFileInNestedModule() {
		Path file = root.resolve("group/child/src/main/groovy/c/C.groovy");
		Assertions.assertEquals(root.resolve("group/child"), ModuleLocator.findModuleRoot(root, file));
	}

	@Test
	void testFindModuleRootFallsBackToWorkspaceRoot() {
		Assertions.assertEquals(root, ModuleLocator.findModuleRoot(root, root.resolve("scripts/Loose.groovy")));
		Assertions.assertEquals(root, ModuleLocator.findModuleRoot(root, root.resolve("docs/Doc.groovy")));
	}

	@Test
	void testFindModuleRootOutsideOfWorkspace() {
		Path outside = tempDir.resolve("elsewhere/src/X.groovy");
		Assertions.assertEquals(root, ModuleLocator.findModuleRoot(root, outside));
	}

	@Test
	void testFindModuleRootWithoutWorkspace() {
		Assertions.assertNull(ModuleLocator.findModuleRoot(null, root.resolve("mod-a/pom.xml")));
	}

	@Test
	void testFindModuleRootDoesNotGoAboveWorkspaceRoot() throws IOException {
		// the workspace is a folder of a module: the module above it is ignored
		Path workspace = root.resolve("mod-a/src");
		Path file = workspace.resolve("test/groovy/a/ASpec.groovy");
		Assertions.assertEquals(workspace, ModuleLocator.findModuleRoot(workspace, file));
	}

	@Test
	void testWorkspaceRootIsModule() throws IOException {
		Path single = tempDir.resolve("single");
		touch(single.resolve("build.gradle"));
		touch(single.resolve("src/main/groovy/S.groovy"));
		Assertions.assertEquals(single, ModuleLocator.findModuleRoot(single, single.resolve("src/main/groovy/S.groovy")));
	}

	@Test
	void testFindAllModuleRoots() {
		List<Path> modules = ModuleLocator.findAllModuleRoots(root);
		Assertions.assertEquals(
				new HashSet<>(Arrays.asList(root.resolve("mod-a"), root.resolve("mod-b"), root.resolve("group/child"))),
				new HashSet<>(modules));
	}

	@Test
	void testGetOutputDirectories() {
		Assertions.assertEquals(Arrays.asList(root.resolve("mod-a/target/classes"), root.resolve("mod-a/target/test-classes")),
				ModuleLocator.getOutputDirectories(root.resolve("mod-a")));
		Assertions.assertEquals(
				Arrays.asList(root.resolve("mod-b/build/classes/groovy/main"), root.resolve("mod-b/build/classes/java/test")),
				ModuleLocator.getOutputDirectories(root.resolve("mod-b")));
		Assertions.assertTrue(ModuleLocator.getOutputDirectories(root.resolve("group/child")).isEmpty());
	}

	@Test
	void testIsIgnoredDirectory() {
		Assertions.assertTrue(ModuleLocator.isIgnoredDirectory(root.resolve("mod-a/target")));
		Assertions.assertTrue(ModuleLocator.isIgnoredDirectory(root.resolve("mod-b/build")));
		Assertions.assertTrue(ModuleLocator.isIgnoredDirectory(root.resolve(".git")));
		Assertions.assertFalse(ModuleLocator.isIgnoredDirectory(root.resolve("mod-a/build")));
		Assertions.assertFalse(ModuleLocator.isIgnoredDirectory(root.resolve("mod-a/src")));
	}

	private static void touch(Path file) throws IOException {
		Files.createDirectories(file.getParent());
		if (!Files.exists(file)) {
			Files.createFile(file);
		}
	}
}
