package org.wpilib.vscode;

import java.util.List;

import org.gradle.api.Action;
import org.gradle.api.Project;
import org.gradle.api.Task;
import org.gradle.api.UnknownTaskException;
import org.gradle.api.internal.tasks.TaskContainerInternal;
import org.gradle.api.tasks.TaskProvider;
import org.gradle.internal.service.ServiceRegistry;
import org.gradle.language.base.internal.ProjectLayout;
import org.gradle.language.nativeplatform.tasks.AbstractNativeSourceCompileTask;
import org.gradle.model.Finalize;
import org.gradle.model.ModelMap;
import org.gradle.model.Mutate;
import org.gradle.model.RuleSource;
import org.gradle.nativeplatform.NativeBinarySpec;
import org.gradle.nativeplatform.toolchain.GccCompatibleToolChain;
import org.gradle.nativeplatform.toolchain.NativeToolChainRegistry;
import org.gradle.nativeplatform.toolchain.VisualCpp;
import org.gradle.nativeplatform.toolchain.internal.msvcpp.UcrtLocator;
import org.gradle.nativeplatform.toolchain.internal.msvcpp.VisualStudioLocator;
import org.gradle.nativeplatform.toolchain.internal.msvcpp.WindowsSdkLocator;
import org.gradle.platform.base.BinaryContainer;
import org.gradle.platform.base.BinarySpec;
import org.gradle.process.internal.ExecActionFactory;
import org.wpilib.vscode.compilecommands.BinaryCompileCommandsTask;
import org.wpilib.vscode.compilecommands.CompileCommand;
import org.wpilib.vscode.compilecommands.TargetedCompileCommandsTask;
import org.wpilib.vscode.tooling.NativeSourceFiles;

public class GradleVsCodeRules extends RuleSource {
  // Gradle also retains eachPlatform actions on the compiler tasks. Only collect
  // platforms while configuring the model, never serialize it with the toolchain.
  private static class CollectPlatform<T> implements Action<T> {
    private final transient List<T> platforms;

    CollectPlatform(List<T> platforms) {
      this.platforms = platforms;
    }

    @Override
    public void execute(T platform) {
      if (platforms != null) {
        platforms.add(platform);
      }
    }
  }

  @Finalize
  void getPlatformToolChains(NativeToolChainRegistry toolChains, ProjectLayout projectLayout) {
    Project project = (Project)projectLayout.getProjectIdentifier();
    Project rootProject = project.getRootProject();
    VsCodeConfigurationExtension ext = rootProject.getExtensions().getByType(VsCodeConfigurationExtension.class);
    toolChains.all(tc -> {
      if (tc instanceof VisualCpp) {
        VisualCpp vtc = (VisualCpp)tc;
        vtc.eachPlatform(new CollectPlatform<>(ext._visualCppPlatforms));
      } else if (tc instanceof GccCompatibleToolChain) {
        GccCompatibleToolChain gtc = (GccCompatibleToolChain)tc;
        gtc.eachPlatform(new CollectPlatform<>(ext._gccLikePlatforms));
      }
    });
  }

  @Mutate
  void createVsCodeConfigTasks(ModelMap<Task> tasks, BinaryContainer bins, ProjectLayout projectLayout, ServiceRegistry serviceRegistry) {

    VisualStudioLocator locator = serviceRegistry.get(VisualStudioLocator.class);
    WindowsSdkLocator sdkLocator = serviceRegistry.get(WindowsSdkLocator.class);
    UcrtLocator ucrtLocator = serviceRegistry.get(UcrtLocator.class);

    ExecActionFactory execActionFactory = serviceRegistry.get(ExecActionFactory.class);

    Project project = (Project)projectLayout.getProjectIdentifier();
    Project rootProject = project.getRootProject();
    VsCodeConfigurationExtension ext = rootProject.getExtensions().getByType(VsCodeConfigurationExtension.class);

    ext._vsLocator = locator;
    ext._vssdkLocator = sdkLocator;
    ext._vsucrtLocator = ucrtLocator;
    ext._execActionFactory = execActionFactory;

    for(BinarySpec oBin : bins) {
      if (!(oBin instanceof NativeBinarySpec)) {
        continue;
      }
      NativeBinarySpec bin = (NativeBinarySpec)oBin;
      ext._binaries.add(bin);

      if (!bin.isBuildable()) {
        continue;
      }

      bin.getTasks().withType(AbstractNativeSourceCompileTask.class, compileTask -> {

        TaskProvider<TargetedCompileCommandsTask> targetedTask;
        try {
          targetedTask = project.getRootProject().getTasks().named("generateCompileCommands", TargetedCompileCommandsTask.class);
        } catch (UnknownTaskException e) {
          targetedTask = project.getRootProject().getTasks().register("generateCompileCommands", TargetedCompileCommandsTask.class, task -> {
            task.setGroup("CompileCommands");
            task.setDescription("Generate compile_commands.json");
            task.getTargetedCompileCommands().set(rootProject.getLayout().getBuildDirectory().dir(CompileCommand.TARGETED_COMPILE_COMMANDS_FOLDER));
          });
        }

        String ccName = compileTask.getName() + "CompileCommands";
        TaskProvider<BinaryCompileCommandsTask> binaryTask = project.getTasks().register(ccName, BinaryCompileCommandsTask.class, ccTask -> {
          // Apply model.tasks rules even when the compile task itself is not in the graph.
          ccTask.getCompileTask().set(project.provider(() -> {
            ((TaskContainerInternal) project.getTasks()).prepareForExecution(compileTask);
            return compileTask;
          }));
          ccTask.getIncludes().from(ccTask.getCompileTask().map(task ->
              NativeSourceFiles.includes(project.getObjects(), bin, task.getIncludes())));
          ccTask.getBuildType().set(bin.getBuildType());
          ccTask.getOutputDirectory().set(project.getLayout().getBuildDirectory().dir(CompileCommand.BINARY_COMPILE_COMMANDS_FOLDER + "/" + ccName));
        });

        targetedTask.configure(tt -> {
          BinaryCompileCommandsTask bt = binaryTask.get();
          tt.dependsOn(bt);
          tt.getBinaryCompileDirectories().add(bt.getOutputDirectory());
        });
      });
    }
  }
}
