package mill.javalib.bsp

import java.net.URI
import java.nio.file.Path

import coursier.Fetch
import mill.api.daemon.internal.bsp.BspJavaModuleApi
import mill.api.daemon.internal.bsp.BspJavaModuleApi.MvnDependencyModule
import mill.Task
import mill.api.daemon.internal.{EvaluatorApi, internal}
import mill.api.ModuleCtx
import mill.javalib.{JavaModule, SemanticDbJavaModule}
import mill.javalib.internal.WrappedSources
import mill.api.JsonFormatters.given
import mill.api.daemon.internal.TaskApi

trait BspJavaModule extends mill.api.Module with BspJavaModuleApi {
  private[mill] def isScript: Boolean = false

  def javaModuleRef: mill.api.ModuleRef[JavaModule & BspModule]
  val jm = javaModuleRef()
  override private[mill] def bspBuildTargetInverseSources[T](
      id: T,
      searched: String
  ): Task[Seq[T]] =
    Task.Anon {
      val srcFiles = jm.allSourceFiles().map(_.path)
      val baseSrc = jm.allSources().map(_.path).filter(os.isFile)
      val found = (srcFiles ++ baseSrc).map(jm.sanitizeUri).contains(searched)
      if (found) Seq(id) else Seq()
    }

  override private[mill] def bspBuildTargetJavacOptions(
      needsToMergeResourcesIntoCompileDest: Boolean,
      clientWantsSemanticDb: Boolean
  ): Task[EvaluatorApi => (
      classesPath: Path,
      javacOptions: Seq[String],
      classpath: Seq[String]
  )] = {
    val classesPathTask = jm match {
      case sem: SemanticDbJavaModule if clientWantsSemanticDb =>
        sem.bspCompiledClassesAndSemanticDbFiles
      case m => m.bspCompileClassesPath(needsToMergeResourcesIntoCompileDest)
    }
    Task.Anon { (ev: EvaluatorApi) =>
      (
        classesPathTask().resolve(os.Path(ev.outPathJava)).toNIO,
        jm.javacOptions() ++ jm.mandatoryJavacOptions(),
        jm.bspCompileClasspath(needsToMergeResourcesIntoCompileDest).apply().apply(ev)
      )
    }
  }

  override private[mill] def bspBuildTargetDependencySources
      : Task.Simple[(
          resolvedDepsSources: Seq[Path],
          unmanagedClasspath: Seq[Path]
      )] = Task {
    (
      resolvedDepsSources = jm.bspMvnDependencySources().map(_.path.toNIO),
      unmanagedClasspath = jm.unmanagedClasspath().map(_.path.toNIO)
    )
  }

  /** The resolved dependencies with their jars and sources jars */
  private[mill] def bspMvnDependencyModules: Task.Simple[Seq[MvnDependencyModule]] = Task {
    val resolved = jm.resolvedMvnDeps0(sources = false)()
    // a resolution has one version per module
    def filesByModule(result: Fetch.Result) =
      result.detailedArtifacts0
        .groupMap((dep, _, _, _) => dep.module)((_, _, _, file) => os.Path(file).toNIO)
        .view.mapValues(_.distinct).toMap
    val jars = filesByModule(resolved)
    val sourcesJars = filesByModule(jm.resolvedMvnDeps0(sources = true)())
    // full list of dependencies, including transitive ones
    resolved.resolution.orderedDependencies.distinctBy(_.module).map { d =>
      (
        organization = d.module.organization.value,
        name = d.module.name.value,
        version = d.version,
        jars = jars.getOrElse(d.module, Nil),
        sourcesJars = sourcesJars.getOrElse(d.module, Nil)
      )
    }
  }

  override private[mill] def bspBuildTargetDependencyModules: Task[EvaluatorApi => (
      mvnDeps: Seq[MvnDependencyModule],
      classpathJars: Seq[Path]
  )] = Task.Anon {
    val mvnDeps = bspMvnDependencyModules()
    val classpath = jm.bspCompileClasspath(needsToMergeResourcesIntoCompileDest = false)()
    (ev: EvaluatorApi) =>
      (
        mvnDeps = mvnDeps,
        classpathJars = classpath(ev)
          .map(uri => Path.of(URI(uri)))
          .filter(_.getFileName.toString.endsWith(".jar"))
      )
  }

  override private[mill] def bspBuildTargetSources
      : Task.Simple[(sources: Seq[Path], generatedSources: Seq[Path])] = {

    if (isScript) {
      Task {
        (Seq(javaModuleRef().moduleDir.toNIO), Seq.empty[Path])
      }
    } else {
      Task {
        (
          jm.sources().map(_.path.toNIO),
          jm.generatedSources().map(_.path.toNIO) ++ Seq(jm.compileGeneratedSources().toNIO)
        )
      }
    }
  }

  override def bspBuildTargetWrappedSources
      : TaskApi[(magicOffsetHeader: Option[String], sources: Seq[(Path, Path)])] =
    if (isScript)
      Task((magicOffsetHeader = Option.empty[String], sources = Seq.empty[(Path, Path)]))
    else
      Task {
        (
          magicOffsetHeader = WrappedSources.magicOffsetHeader(scalacOptionsTask()),
          sources = jm.wrappedSources().map {
            case (original, generated) =>
              (original.path.toNIO, generated.path.toNIO)
          }
        )
      }

  override private[mill] def bspBuildTargetResources = Task.Anon {
    jm.resources().map(_.path.toNIO)
  }

  def scalacOptionsTask = Task.Anon(Seq.empty[String])

  override private[mill] def bspBuildTargetScalacOptions(
      needsToMergeResourcesIntoCompileDest: Boolean,
      enableJvmCompileClasspathProvider: Boolean,
      clientWantsSemanticDb: Boolean
  ): Task[(Seq[String], EvaluatorApi => Seq[String], EvaluatorApi => java.nio.file.Path)] = {

    val compileClasspathTask: Task[EvaluatorApi => Seq[String]] =
      if (enableJvmCompileClasspathProvider) {
        // We have a dedicated request for it
        Task.Anon {
          (_: EvaluatorApi) => Seq.empty[String]
        }
      } else {
        jm.bspCompileClasspath(needsToMergeResourcesIntoCompileDest)
      }

    val classesPathTask =
      if (clientWantsSemanticDb) {
        Task.Anon((e: EvaluatorApi) =>
          jm.bspCompiledClassesAndSemanticDbFiles().resolve(os.Path(e.outPathJava)).toNIO
        )
      } else {
        Task.Anon((e: EvaluatorApi) =>
          jm.bspCompileClassesPath(
            needsToMergeResourcesIntoCompileDest
          )().resolve(os.Path(e.outPathJava)).toNIO
        )
      }

    Task.Anon {
      (scalacOptionsTask(), compileClasspathTask(), classesPathTask())
    }
  }

  override private[mill] def bspBuildTargetScalaMainClasses
      : Task.Simple[(
          classes: Seq[String],
          forkArgs: Seq[String],
          forkEnv: Map[String, String]
      )] =
    Task {
      (jm.allLocalMainClasses(), jm.forkArgs(), jm.allForkEnv())
    }

  override private[mill] def bspLoggingTest = Task.Anon {
    System.out.println("bspLoggingTest from System.out")
    System.err.println("bspLoggingTest from System.err")
    Console.out.println("bspLoggingTest from Console.out")
    Console.err.println("bspLoggingTest from Console.err")
    Task.log.info("bspLoggingTest from Task.log.info")
  }

}

object BspJavaModule {
  trait Wrap(jm0: JavaModule & BspModule) extends mill.api.Module {
    override def moduleCtx: ModuleCtx = jm0.moduleCtx
    override protected[mill] implicit def moduleNestedCtx: ModuleCtx.Nested = jm0.moduleNestedCtx
    @internal
    object internalBspJavaModule extends BspJavaModule {
      private[mill] def isScript = jm0.isScript
      def javaModuleRef = mill.api.ModuleRef(jm0)
    }
  }

}
