package mill.androidlib.bsp

import mill.api.daemon.internal.bsp.BspJavaModuleApi.MvnDependencyModule
import mill.api.daemon.internal.internal
import mill.api.JsonFormatters.given
import mill.api.{ModuleCtx, Task, experimental}
import mill.androidlib.AndroidModule
import mill.javalib.bsp.BspModule

@experimental
trait BspAndroidModule extends mill.javalib.bsp.BspJavaModule {

  def javaModuleRef: mill.api.ModuleRef[AndroidModule & BspModule]

  /** Replaces the AARs of the dependencies with their `classes.jar`s */
  override private[mill] def bspMvnDependencyModules: Task.Simple[Seq[MvnDependencyModule]] =
    Task {
      val classesJars = javaModuleRef().androidAarMvnDeps().map(_.path.toNIO)
        .zip(javaModuleRef().androidUnpackedAarMvnDeps().map(_.classesJar.map(_.path.toNIO)))
        .toMap
      super.bspMvnDependencyModules().map { dep =>
        (
          organization = dep.organization,
          name = dep.name,
          version = dep.version,
          jars = dep.jars.flatMap(jar => classesJars.getOrElse(jar, Some(jar))),
          sourcesJars = dep.sourcesJars
        )
      }
    }
}

object BspAndroidModule {
  trait Wrap(jm0: AndroidModule & BspModule) extends mill.api.Module {
    override def moduleCtx: ModuleCtx = jm0.moduleCtx
    override protected[mill] implicit def moduleNestedCtx: ModuleCtx.Nested = jm0.moduleNestedCtx
    @internal
    object internalBspJavaModule extends BspAndroidModule {
      private[mill] def isScript = jm0.isScript
      def javaModuleRef = mill.api.ModuleRef(jm0)
    }
  }

}
