package org.wpilib.vscode.tooling;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import org.gradle.api.Buildable;
import org.gradle.api.file.ConfigurableFileCollection;
import org.gradle.api.file.FileCollection;
import org.gradle.api.file.FileTree;
import org.gradle.api.file.SourceDirectorySet;
import org.gradle.api.internal.file.CompositeFileCollection;
import org.gradle.api.internal.file.DefaultSourceDirectorySet;
import org.gradle.api.internal.file.FilteredFileCollection;
import org.gradle.api.internal.file.SubtractingFileCollection;
import org.gradle.api.internal.file.collections.FileCollectionAdapter;
import org.gradle.api.internal.file.collections.MinimalFileSet;
import org.gradle.api.internal.file.collections.ProviderBackedFileCollection;
import org.gradle.api.internal.provider.BuildableBackedProvider;
import org.gradle.api.internal.tasks.AbstractTaskDependencyResolveContext;
import org.gradle.api.internal.tasks.DefaultTaskDependencyFactory;
import org.gradle.api.internal.tasks.TaskDependencyContainer;
import org.gradle.api.model.ObjectFactory;
import org.gradle.api.tasks.TaskDependency;
import org.gradle.api.tasks.util.PatternFilterable;
import org.gradle.language.nativeplatform.HeaderExportingSourceSet;
import org.gradle.nativeplatform.NativeBinarySpec;
import org.gradle.nativeplatform.internal.NativeBinarySpecInternal;

// Gradle snapshots the directory views of native source sets and libraries when
// storing the configuration cache. Keep the original srcDir collections instead.
public final class NativeSourceFiles {
  private final Consumer<FileCollection> retainProducer;
  private final Map<SourceDirectorySet, SourceDirectorySet> libraryHeaders;

  NativeSourceFiles(Consumer<FileCollection> retainProducer) {
    this(retainProducer, Map.of());
  }

  private NativeSourceFiles(Consumer<FileCollection> retainProducer,
      Map<SourceDirectorySet, SourceDirectorySet> libraryHeaders) {
    this.retainProducer = retainProducer;
    this.libraryHeaders = libraryHeaders;
  }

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

  List<FileCollection> directoryRoots(SourceDirectorySet directories) {
    if (!(directories instanceof TaskDependencyContainer container)) {
      return List.of(directories.getSourceDirectories());
    }
    List<FileCollection> roots = new ArrayList<>();
    visitInputs(container, input -> {
      if (input instanceof SourceDirectorySet nested) {
        roots.addAll(directoryRoots(nested));
      } else {
        roots.add(expand(input));
      }
    });
    return roots;
  }

  private FileCollection expandElements(ProviderBackedFileCollection files) {
    if (!(files.getProvider() instanceof BuildableBackedProvider<?, ?> elements)
        || elements.getType() != Set.class) {
      return files;
    }

    // Gradle 9.2 exposes the collection behind getElements() only through
    // this field. Visiting its dependencies would lose filters and subtraction.
    Object backing;
    try {
      var field = BuildableBackedProvider.class.getDeclaredField("buildable");
      backing = field.trySetAccessible() ? field.get(elements) : null;
    } catch (ReflectiveOperationException | SecurityException ignored) {
      // Preserve the provider if this Gradle version uses another layout.
      return files;
    }
    if (backing instanceof FileCollection collection) {
      FileCollection expanded = expand(collection);
      return expanded == collection ? files : expanded;
    }
    return files;
  }

  // A wrapper can carry its own builtBy tasks. Keep it in the task graph
  // when replacing its contents with the underlying directory collections.
  FileCollection expand(FileCollection files) {
    if (files instanceof FilteredFileCollection filtered) {
      FileCollection child = expand(filtered.getCollection());
      return child == filtered.getCollection() ? files : child.filter(filtered.getFilterSpec());
    }
    if (files instanceof SubtractingFileCollection difference) {
      FileCollection left = expand(difference.getLeft());
      // Gradle takes build dependencies only from the left operand. Keep
      // exclusions live without adding their producers to the task graph.
      var exclusions = new NativeSourceFiles(ignored -> {}, libraryHeaders);
      FileCollection right = exclusions.expand(difference.getRight());
      return left == difference.getLeft() && right == difference.getRight() ? files : left.minus(right);
    }

    List<FileCollection> roots = new ArrayList<>();
    if (files instanceof FileCollectionAdapter adapter) {
      visitInputs(adapter, input -> {
        if (input instanceof SourceDirectorySet source) {
          // A sourceDirectories view depends on its owner. A native library's
          // header view depends on the source set of each exporting input.
          SourceDirectorySet dirs = source.getSourceDirectories() == files ? source : libraryHeaders.get(source);
          if (dirs != null) {
            roots.addAll(directoryRoots(dirs));
          }
        }
      });
    } else if (files instanceof CompositeFileCollection composite && !(files instanceof FileTree)) {
      // Only an unmodified elements view can be replaced by its backing
      // collection. Preserve the transformations of mapped providers.
      if (files instanceof ProviderBackedFileCollection provider
          && provider.getProvider().getProducer().isKnown()) {
        return expandElements(provider);
      }
      visitInputs(composite, roots::add);
      boolean changed = false;
      for (var it = roots.listIterator(); it.hasNext();) {
        FileCollection child = it.next();
        FileCollection expanded = expand(child);
        if (expanded != child) {
          it.set(expanded);
          changed = true;
        }
      }
      if (!changed) {
        return files;
      }
    }
    if (roots.isEmpty()) {
      return files;
    }
    retainProducer.accept(files);
    return roots.stream().reduce(FileCollection::plus).orElseThrow();
  }

  public static FileCollection includes(ObjectFactory objects, NativeBinarySpec binary,
      ConfigurableFileCollection includes) {
    ConfigurableFileCollection result = objects.fileCollection();
    Map<SourceDirectorySet, SourceDirectorySet> libraryHeaders = new IdentityHashMap<>();
    if (binary instanceof NativeBinarySpecInternal spec) {
      for (var dependency : spec.getDependentBinaries()) {
        if (dependency instanceof NativeBinarySpec library) {
          for (var input : library.getInputs().withType(HeaderExportingSourceSet.class)) {
            libraryHeaders.put(input.getSource(), input.getExportedHeaders());
          }
        }
      }
    }
    for (var input : binary.getInputs().withType(HeaderExportingSourceSet.class)) {
      if (includes.getFrom().contains(input.getExportedHeaders().getSourceDirectories())) {
        result.builtBy(input);
      }
    }
    return result.from(new NativeSourceFiles(result::builtBy, libraryHeaders).expand(includes));
  }

  public static FileCollection systemIncludes(ObjectFactory objects, ConfigurableFileCollection includes) {
    ConfigurableFileCollection result = objects.fileCollection();
    return result.from(new NativeSourceFiles(result::builtBy).expand(includes));
  }

  private void sourceTrees(ConfigurableFileCollection result, SourceDirectorySet set,
      PatternFilterable filter) {
    if (!(set instanceof DefaultSourceDirectorySet directories)) {
      result.from(set);
      return;
    }

    // A copy shares the complete pattern set (including Spec filters) but has
    // no roots. Use one fixed directory to get its patterns without resolving
    // any of the original directories before their producers run.
    var copy = new DefaultSourceDirectorySet(directories, DefaultTaskDependencyFactory.withNoAssociatedProject());
    copy.srcDir(".");
    var patterns = copy.getSrcDirTrees().iterator().next().getPatterns();
    visitInputs(directories, input -> {
      if (input instanceof SourceDirectorySet nested) {
        // source(other) inherits the nested patterns and the outer filter.
        sourceTrees(result, nested, filter);
      } else {
        result.from(expand(input).getAsFileTree().matching(patterns).matching(filter));
      }
    });
  }

  public static FileCollection sources(ObjectFactory objects, ConfigurableFileCollection sources) {
    ConfigurableFileCollection result = objects.fileCollection().builtBy(sources);
    NativeSourceFiles inputs = new NativeSourceFiles(result::builtBy);
    for (Object input : sources.getFrom()) {
      if (input instanceof SourceDirectorySet set) {
        inputs.sourceTrees(result, set, set.getFilter());
      } else {
        result.from(input);
      }
    }
    return result;
  }
}
