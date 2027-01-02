package org.wpilib.vscode.tooling;

import java.io.File;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import org.gradle.api.file.FileCollection;
import org.gradle.api.file.SourceDirectorySet;
import org.gradle.internal.os.OperatingSystem;
import org.gradle.language.base.LanguageSourceSet;
import org.gradle.language.c.CSourceSet;
import org.gradle.language.cpp.CppSourceSet;
import org.gradle.language.nativeplatform.HeaderExportingSourceSet;
import org.gradle.nativeplatform.NativeBinarySpec;
import org.gradle.nativeplatform.NativeDependencySet;
import org.gradle.nativeplatform.NativeExecutableBinarySpec;
import org.gradle.nativeplatform.SharedLibraryBinarySpec;
import org.gradle.nativeplatform.internal.NativeBinarySpecInternal;
import org.gradle.nativeplatform.platform.internal.NativePlatformInternal;
import org.gradle.nativeplatform.toolchain.Clang;
import org.gradle.nativeplatform.toolchain.GccCompatibleToolChain;
import org.gradle.nativeplatform.toolchain.GccPlatformToolChain;
import org.gradle.nativeplatform.toolchain.NativeToolChain;
import org.gradle.nativeplatform.toolchain.VisualCppPlatformToolChain;
import org.gradle.nativeplatform.toolchain.internal.ToolType;
import org.gradle.nativeplatform.toolchain.internal.msvcpp.VisualCpp;
import org.gradle.nativeplatform.toolchain.internal.msvcpp.VisualStudioInstall;
import org.gradle.nativeplatform.toolchain.internal.tools.CommandLineToolConfigurationInternal;
import org.gradle.nativeplatform.toolchain.internal.tools.CommandLineToolSearchResult;
import org.gradle.nativeplatform.toolchain.internal.tools.ToolSearchPath;
import org.gradle.platform.base.internal.toolchain.SearchResult;
import org.wpilib.vscode.VsCodeConfigurationExtension;
import org.wpilib.vscode.dependencies.SourceContainingNativeDependencySet;
import org.wpilib.vscode.tooling.models.BinaryObject;
import org.wpilib.vscode.tooling.models.BinaryObjectImpl;
import org.wpilib.vscode.tooling.models.Source;
import org.wpilib.vscode.tooling.models.SourceBinaryPairImpl;
import org.wpilib.vscode.tooling.models.SourceSet;
import org.wpilib.vscode.tooling.models.SourceSetImpl;
import org.wpilib.vscode.tooling.models.ToolChains;
import org.wpilib.vscode.tooling.models.ToolChainsImpl;

public class ToolChainGenerator {
  private static String normalizeDriveLetter(String path) {
    if (OperatingSystem.current().isWindows() && path.charAt(1) == ':') {
      return Character.toUpperCase(path.charAt(0)) + path.substring(1);
    }
    return path;
  }

  public record BinaryDependencies(ToolChains platform, BinaryObject binary,
      List<FileCollection> headers, List<FileCollection> sources) {}

  public record SourceDirectories(Source target, List<FileCollection> roots) {}

  // Keep Gradle file collections separate from the plain model serialized to JSON.
  public static final class Inputs {
    private final Set<ToolChains> toolChains = new LinkedHashSet<>();
    private final List<BinaryDependencies> dependencies = new ArrayList<>();
    private final List<SourceDirectories> sourceDirectories = new ArrayList<>();
    // Keep the original views only while Gradle constructs the task graph.
    private final transient List<FileCollection> producers = new ArrayList<>();
    private final transient NativeSourceFiles files = new NativeSourceFiles(producers::add);

    private void addSource(Source target, SourceDirectorySet directories) {
      sourceDirectories.add(new SourceDirectories(target, files.directoryRoots(directories)));
      target.getIncludes().addAll(directories.getIncludes());
      target.getExcludes().addAll(directories.getExcludes());
    }

    public List<FileCollection> getDependencyRoots() {
      List<FileCollection> roots = new ArrayList<>(producers);
      for (BinaryDependencies dep : dependencies) {
        roots.addAll(dep.headers());
        roots.addAll(dep.sources());
      }
      for (SourceDirectories source : sourceDirectories) {
        roots.addAll(source.roots());
      }
      return roots;
    }

    private static Set<String> paths(List<FileCollection> collections) {
      Set<String> paths = new LinkedHashSet<>();
      for (FileCollection roots : collections) {
        for (File root : roots) {
          paths.add(root.toString() + File.separator);
        }
      }
      return paths;
    }

    public Set<ToolChains> resolve() {
      // Source directories participate in the hash of a source/binary pair.
      for (ToolChains tc : toolChains) {
        tc.getSourceBinaries().clear();
      }
      for (SourceDirectories source : sourceDirectories) {
        source.target().setSrcDirs(paths(source.roots()).stream()
            .map(ToolChainGenerator::normalizeDriveLetter)
            .collect(Collectors.toCollection(LinkedHashSet::new)));
      }
      for (BinaryDependencies dep : dependencies) {
        Set<String> headers = paths(dep.headers());
        Set<String> sources = paths(dep.sources());
        BinaryObject bin = dep.binary();
        bin.getLibHeaders().addAll(headers);
        ToolChains tc = dep.platform();
        tc.getAllLibFiles().addAll(headers);
        tc.getAllLibFiles().addAll(sources);
        tc.getAllLibHeaders().addAll(headers);
        tc.getAllLibSources().addAll(sources);

        for (SourceSet ss : bin.getSourceSets()) {
          tc.getSourceBinaries().add(new SourceBinaryPairImpl(ss, ss.getSource(),
              bin.getComponentName(), bin.isExecutable(), bin.isSharedLibrary()));
          tc.getSourceBinaries().add(new SourceBinaryPairImpl(ss, ss.getExportedHeaders(),
              bin.getComponentName(), bin.isExecutable(), bin.isSharedLibrary()));
        }
      }
      return toolChains;
    }
  }

  public static Set<ToolChains> generateToolChains(VsCodeConfigurationExtension ext) {
    if (ext._toolChainsStore == null) {
      ext._toolChainsStore = prepare(ext).resolve();
    }
    return ext._toolChainsStore;
  }

  public static Inputs prepare(VsCodeConfigurationExtension ext) {
    Inputs inputs = new Inputs();
    Set<ToolChains> toolChains = inputs.toolChains;

    for (NativeBinarySpec bin : ext._binaries) {
      if (!bin.isBuildable()) {
        continue;
      }

      BinaryObjectImpl bo = new BinaryObjectImpl();

      for (LanguageSourceSet sSet : bin.getInputs()) {
        if (sSet instanceof HeaderExportingSourceSet) {
          if (!(sSet instanceof CppSourceSet) && !(sSet instanceof CSourceSet)) {
            continue;
          }
          HeaderExportingSourceSet hSet = (HeaderExportingSourceSet) sSet;
          SourceSetImpl s = new SourceSetImpl();

          inputs.addSource(s.getSource(), hSet.getSource());
          inputs.addSource(s.getExportedHeaders(), hSet.getExportedHeaders());

          for (Map.Entry<String, String> macro : bin.getCppCompiler().getMacros().entrySet()) {
            if (macro.getValue() == null) {
              s.getMacros().add(macro.getKey());
            } else {
              s.getMacros().add(macro.getKey() + "=" + macro.getValue());
            }
          }

          bo.getSourceSets().add(s);

          if (sSet instanceof CppSourceSet) {
            s.getArgs().addAll(bin.getCppCompiler().getArgs());
            for (Map.Entry<String, String> macro : bin.getCppCompiler().getMacros().entrySet()) {
              if (macro.getValue() == null) {
                s.getMacros().add(macro.getKey());
              } else {
                s.getMacros().add(macro.getKey() + "=" + macro.getValue());
              }
            }
            s.cpp = true;
          } else if (sSet instanceof CSourceSet) {
            s.getArgs().addAll(bin.getcCompiler().getArgs());
            for (Map.Entry<String, String> macro : bin.getcCompiler().getMacros().entrySet()) {
              if (macro.getValue() == null) {
                s.getMacros().add(macro.getKey());
              } else {
                s.getMacros().add(macro.getKey() + "=" + macro.getValue());
              }
            }
            s.cpp = false;
          }

        }
      }

      bo.componentName = bin.getComponent().getName();

      bo.sharedLibrary = (bin instanceof SharedLibraryBinarySpec);
      bo.executable = (bin instanceof NativeExecutableBinarySpec);

      ToolChainsImpl tci = new ToolChainsImpl();

      tci.flavor = bin.getFlavor().getName();
      tci.buildType = bin.getBuildType().getName();

      tci.architecture = bin.getTargetPlatform().getArchitecture().getName();
      tci.operatingSystem = bin.getTargetPlatform().getOperatingSystem().getName();

      tci.name = bin.getTargetPlatform().getName();

      boolean added = toolChains.add(tci);

      ToolChains tc = tci;

      if (!added) {
        for (ToolChains tc2 : toolChains) {
          if (tci.equals(tc2)) {
            tc = tc2;
          }
        }
      } else {
        CommandLineToolConfigurationInternal cppInternal = null;
        CommandLineToolConfigurationInternal cInternal = null;

        NativeToolChain toolChain = bin.getToolChain();

        for (VisualCppPlatformToolChain msvcPlat : ext._visualCppPlatforms) {
          if (msvcPlat.getPlatform().equals(bin.getTargetPlatform())) {
            tci.msvc = true;
            cppInternal = (CommandLineToolConfigurationInternal) msvcPlat.getCppCompiler();
            cInternal = (CommandLineToolConfigurationInternal) msvcPlat.getcCompiler();

            if (toolChain instanceof org.gradle.nativeplatform.toolchain.VisualCpp) {
              org.gradle.nativeplatform.toolchain.VisualCpp vcpp = (org.gradle.nativeplatform.toolchain.VisualCpp) toolChain;
              SearchResult<VisualStudioInstall> vsiSearch = ext._vsLocator.locateComponent(vcpp.getInstallDir());
              if (vsiSearch.isAvailable()) {
                VisualStudioInstall vsi = vsiSearch.getComponent();
                VisualCpp vscpp = vsi.getVisualCpp().forPlatform((NativePlatformInternal) bin.getTargetPlatform());
                tci.cppPath = vscpp.getCompilerExecutable().toString();
                tci.cPath = vscpp.getCompilerExecutable().toString();
                break;
              }
            }
          }
        }

        for (GccPlatformToolChain gccPlat : ext._gccLikePlatforms) {
          if (gccPlat.getPlatform().equals(bin.getTargetPlatform()) && toolChain instanceof GccCompatibleToolChain) {
            tci.msvc = false;
            tci.gcc = !(toolChain instanceof Clang);
            GccCompatibleToolChain gccToolC = (GccCompatibleToolChain)toolChain;
            cppInternal = (CommandLineToolConfigurationInternal) gccPlat.getCppCompiler();
            cInternal = (CommandLineToolConfigurationInternal) gccPlat.getcCompiler();
            tci.cppPath = gccPlat.getCppCompiler().getExecutable();
            tci.cPath = gccPlat.getcCompiler().getExecutable();

            ToolSearchPath tsp = new ToolSearchPath(OperatingSystem.current());
            tsp.setPath(gccToolC.getPath());
            CommandLineToolSearchResult cppSearch = tsp.locate(ToolType.CPP_COMPILER,
                gccPlat.getCppCompiler().getExecutable());
            if (cppSearch.isAvailable()) {
              tci.cppPath = cppSearch.getTool().toString();
            }
            CommandLineToolSearchResult cSearch = tsp.locate(ToolType.C_COMPILER,
                gccPlat.getcCompiler().getExecutable());
            if (cSearch.isAvailable()) {
              tci.cPath = cSearch.getTool().toString();
            }
            if (cppSearch.isAvailable() && cSearch.isAvailable()) {
              break;
            }
          }
        }

        List<String> list = new ArrayList<>();
        cppInternal.getArgAction().execute(list);

        for (int i = 0; i < list.size(); i++) {
          String trim = list.get(i).trim();
          if (trim.startsWith("-D") || trim.startsWith("/D")) {
            list.remove(i);
          } else {
            continue;
          }
          tc.getSystemCppMacros().add(trim.substring(2));
        }

        tc.getSystemCppArgs().addAll(list);

        list.clear();

        cInternal.getArgAction().execute(list);

        for (int i = 0; i < list.size(); i++) {
          String trim = list.get(i).trim();
          if (trim.startsWith("-D") || trim.startsWith("/D")) {
            list.remove(i);
          } else {
            continue;
          }
          tc.getSystemCMacros().add(trim.substring(2));
        }

        tc.getSystemCArgs().addAll(list);

      }

      List<FileCollection> headers = new ArrayList<>();
      List<FileCollection> sources = new ArrayList<>();
      for (var resolution : ((NativeBinarySpecInternal) bin).getAllResolutions()) {
        NativeDependencySet dep = resolution.getNativeDependencySet();
        if (resolution.getLibraryBinary() instanceof NativeBinarySpec library) {
          inputs.producers.add(dep.getIncludeRoots());
          for (var input : library.getInputs().withType(HeaderExportingSourceSet.class)) {
            headers.addAll(inputs.files.directoryRoots(input.getExportedHeaders()));
          }
        } else {
          headers.add(inputs.files.expand(dep.getIncludeRoots()));
        }
        if (dep instanceof SourceContainingNativeDependencySet sourceDep) {
          sources.add(inputs.files.expand(sourceDep.getSourceRoots()));
        }
      }
      inputs.dependencies.add(new BinaryDependencies(tc, bo, headers, sources));
      tc.getNameBinaryMap().put(bo.getComponentName(), tc.getBinaries().size());
      tc.getBinaries().add(bo);
    }

    return inputs;
  }
}
