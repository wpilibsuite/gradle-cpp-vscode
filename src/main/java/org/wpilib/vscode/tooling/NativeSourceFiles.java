package org.wpilib.vscode.tooling;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.gradle.api.Buildable;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.SourceDirectorySet;
import org.gradle.api.internal.file.collections.MinimalFileSet;
import org.gradle.api.internal.tasks.AbstractTaskDependencyResolveContext;
import org.gradle.api.internal.tasks.TaskDependencyContainer;
import org.gradle.api.tasks.TaskDependency;

// Gradle snapshots the directory views of native source sets and libraries when
// storing the configuration cache. Keep the original srcDir collections instead.
final class NativeSourceFiles {
  private NativeSourceFiles() {}

  private static void visitInputs(TaskDependencyContainer container, Consumer<FileCollection> visitor) {
    container.visitDependencies(new AbstractTaskDependencyResolveContext() {
      @Override
      public void add(Object dependency) {
        if (dependency instanceof FileCollection files) {
          visitor.accept(files);
        } else if (dependency instanceof MinimalFileSet && dependency instanceof Buildable buildable) {
          add(buildable.getBuildDependencies());
        } else if (!(container instanceof ConfigurableFileCollection)
            && dependency instanceof TaskDependency && dependency instanceof TaskDependencyContainer nested) {
          nested.visitDependencies(this);
        }
      }
    });
  }

  static List<FileCollection> directoryRoots(SourceDirectorySet directories) {
    if (!(directories instanceof TaskDependencyContainer container)) {
      return List.of(directories.getSourceDirectories());
    }
    List<FileCollection> roots = new ArrayList<>();
    visitInputs(container, input -> {
      if (input instanceof SourceDirectorySet nested) {
        roots.addAll(directoryRoots(nested));
      } else {
        roots.add(input);
      }
    });
    return roots;
  }
}
