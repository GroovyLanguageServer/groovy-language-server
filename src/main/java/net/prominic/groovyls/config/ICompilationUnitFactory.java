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

import java.net.URI;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import net.prominic.groovyls.compiler.control.GroovyLSCompilationUnit;
import net.prominic.groovyls.util.FileContentsTracker;

public interface ICompilationUnitFactory {
	/**
	 * If this factory would normally reuse an existing compilation unit, forces
	 * the creation of a new one.
	 */
	public void invalidateCompilationUnit();

	public List<String> getAdditionalClasspathList();

	public void setAdditionalClasspathList(List<String> classpathList);

	/**
	 * Returns a compilation unit.
	 */
	public default GroovyLSCompilationUnit create(Path workspaceRoot, FileContentsTracker fileContentsTracker) {
		return create(workspaceRoot, workspaceRoot, fileContentsTracker, fileContentsTracker.getChangedURIs());
	}

	/**
	 * Returns the compilation unit of a single module of the workspace. Only
	 * the source files of the module are added to the unit; the compiled
	 * output of the other modules of the workspace is used from the classpath.
	 *
	 * @param workspaceRoot the root of the workspace (may be null)
	 * @param moduleRoot    the root of the module (may be null, or equal to
	 *                      the workspace root)
	 * @param changedUris   the URIs of the module that changed since the last
	 *                      call. Ignored when a new unit is created.
	 */
	public GroovyLSCompilationUnit create(Path workspaceRoot, Path moduleRoot, FileContentsTracker fileContentsTracker,
			Set<URI> changedUris);
}