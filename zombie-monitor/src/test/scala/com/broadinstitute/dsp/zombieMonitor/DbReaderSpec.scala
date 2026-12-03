package com.broadinstitute.dsp
package zombieMonitor

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import cats.syntax.all._
import com.broadinstitute.dsp.DbTestHelper._
import com.broadinstitute.dsp.Generators._
import doobie.Transactor
import doobie.scalatest.IOChecker
import org.broadinstitute.dsde.workbench.google2.DiskName
import org.broadinstitute.dsde.workbench.model.google.GoogleProject
import org.scalatest.flatspec.AnyFlatSpec

import java.util.{Calendar, GregorianCalendar}

/**
 * Not running these tests in CI yet since we'll need to set up mysql container and Leonardo tables in CI. Punt for now
 * For running these tests locally, you can
 *   - Start leonardo mysql container locally
 *   - Run a Leonardo database unit test (e.g. ClusterComponentSpec)
 *   - Run this spec
 */
final class DbReaderSpec extends AnyFlatSpec with CronJobsTestSuite with IOChecker {
  implicit val databaseConfig: DatabaseConfig = ConfigSpec.config.database
  implicit val transactor: Transactor[IO] = yoloTransactor

  it should "build activeDisksQuery properly" taggedAs DbTest in {
    check(DbReader.activeDisksQuery)
  }

  it should "build gceGalaxyAppsQuery properly" taggedAs DbTest in {
    check(DbReader.gceGalaxyAppsQuery)
  }

  it should "build activeRuntime properly" taggedAs DbTest in {
    check(DbReader.activeRuntimeQuery)
  }

  // This test will fail with `Parameter metadata not available for the given statement`
  // This works fine for real, but doesn't work `check` due to limited support for metadata from mysql
  it should "builds updateDiskStatusQuery properly" ignore {
    check(DbReader.updateDiskStatusQuery(82))
  }

  it should "return active runtimes that are older than an hour" taggedAs DbTest in {
    forAll { (rt: Runtime) =>
      val runtime = Runtime.setStatus(rt, "Running")
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)

        val oldTimeStamp = new GregorianCalendar(2020, Calendar.OCTOBER, 1).getTime().toInstant
        for {
          runtimeConfigId <- insertRuntimeConfig(runtime.cloudService)
          id <- insertRuntime(runtime, runtimeConfigId, oldTimeStamp)
          runtimes <- dbReader.getRuntimeCandidate.compile.toList
        } yield runtimes should contain theSameElementsAs List(Runtime.setId(runtime, id))
      }
      res.unsafeRunSync()
    }
  }

  it should "not return runtimes that were created within the past hour" taggedAs DbTest in {
    forAll { (rt: Runtime) =>
      val runtime = Runtime.setStatus(rt, "Running")
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)
        for {
          now <- IO.realTimeInstant
          runtimeConfigId <- insertRuntimeConfig(runtime.cloudService)
          _ <- insertRuntime(runtime, runtimeConfigId, now)
          runtimes <- dbReader.getRuntimeCandidate.compile.toList
        } yield runtimes shouldBe List.empty
      }
      res.unsafeRunSync()
    }
  }

  it should "read a disk properly" taggedAs DbTest in {
    forAll { (disk: Disk) =>
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)

        val creatingDisk = disk.copy(diskName = DiskName("disk2"))
        val readyDisk = disk.copy(diskName = DiskName("disk3"))

        for {
          _ <- insertDisk(disk, "Deleted")
          _ <- insertDisk(creatingDisk, "Creating")
          _ <- insertDisk(readyDisk)
          d <- dbReader.getDisksToDeleteCandidate.compile.toList
        } yield d.map(_.copy(id = 0L)) should contain theSameElementsAs List(creatingDisk, readyDisk).map(
          _.copy(id = 0L)
        )
      }
      res.unsafeRunSync()
    }
  }

  it should "update disk properly" taggedAs DbTest in {
    forAll { (disk: Disk) =>
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)
        for {
          id <- insertDisk(disk)
          _ <- dbReader.updateDiskStatus(id)
          status <- getDiskStatus(id)
        } yield status shouldBe "Deleted"
      }
      res.unsafeRunSync()
    }
  }

  it should "return Galaxy apps that have a cloud context and are not deleted, in error or being created" taggedAs DbTest in {
    forAll { (cluster: KubernetesCluster, disk: Disk) =>
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)
        def insertGcpApp(nodepoolId: Long, diskId: Long, status: String): IO[Long] =
          for {
            id <- insertApp(nodepoolId, status.toLowerCase, diskId, status = status)
            _ <- setAppCloudContext(id, "GCP", "project1")
          } yield id
        for {
          diskId <- insertDisk(disk)
          clusterId <- insertK8sCluster(cluster)
          nodepoolId <- insertNodepool(clusterId, "nodepool1", false)
          runningId <- insertGcpApp(nodepoolId, diskId, "RUNNING")
          startingId <- insertGcpApp(nodepoolId, diskId, "STARTING")
          stoppedId <- insertGcpApp(nodepoolId, diskId, "STOPPED")
          _ <- List("DELETED", "ERROR", "PRECREATING", "PROVISIONING").traverse(insertGcpApp(nodepoolId, diskId, _))
          // Created by a Leo version that does not write the cloud context yet.
          _ <- insertApp(nodepoolId, "no-context", diskId)
          apps <- dbReader.getGceGalaxyAppsToDeleteCandidate.compile.toList
        } yield apps should contain theSameElementsAs List(
          GceGalaxyApp(runningId, "running", GoogleProject("project1"), disk.zone),
          GceGalaxyApp(startingId, "starting", GoogleProject("project1"), disk.zone),
          GceGalaxyApp(stoppedId, "stopped", GoogleProject("project1"), disk.zone)
        )
      }
      res.unsafeRunSync()
    }
  }

  it should "mark a Galaxy app deleted, detach its disk and close its usage record" taggedAs DbTest in {
    forAll { (cluster: KubernetesCluster, disk: Disk) =>
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)
        for {
          diskId <- insertDisk(disk)
          clusterId <- insertK8sCluster(cluster)
          nodepoolId <- insertNodepool(clusterId, "nodepool1", false)
          appId <- insertApp(nodepoolId, "app1", diskId)
          _ <- insertAppUsage(appId)
          _ <- dbReader.markGalaxyAppDeleted(appId)
          status <- getAppStatus(appId)
          appDiskId <- getAppDiskId(appId)
          appUsageStopTime <- getAppUsageStopTime(appId)
          appDateAccessedTime <- getAppDateAccessed(appId)
        } yield {
          status shouldBe "DELETED"
          appDiskId shouldBe None
          appUsageStopTime shouldBe appDateAccessedTime
        }
      }
      res.unsafeRunSync()
    }
  }

  it should "update runtime status and unlink PD properly" taggedAs DbTest in {
    forAll { (runtime: Runtime, cloudService: CloudService) =>
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)

        for {
          runtimeConfigId <- insertRuntimeConfig(cloudService)
          runtimeId <- insertRuntime(runtime, runtimeConfigId)
          _ <- dbReader.markRuntimeDeleted(runtimeId)
          status <- getRuntimeStatus(runtimeId)
          pdId <- getPdIdFromRuntimeConfig(runtimeConfigId)
        } yield {
          status shouldBe "Deleted"
          pdId shouldBe None
        }
      }
      res.unsafeRunSync()
    }
  }

  it should "update CLUSTER_ERROR table properly" taggedAs DbTest in {
    forAll { (runtime: Runtime, cloudService: CloudService) =>
      val res = isolatedDbTest.use { _ =>
        val dbReader = DbReader.impl(transactor)

        for {
          runtimeConfigId <- insertRuntimeConfig(cloudService)
          runtimeId <- insertRuntime(runtime, runtimeConfigId)
          _ <- dbReader.insertClusterError(runtimeId, Some(1), "cluster error")
          error <- getRuntimeError(runtimeId)
        } yield {
          error.errorCode shouldBe Some(1)
          error.errorMessage shouldBe "cluster error"
        }
      }
      res.unsafeRunSync()
    }
  }

}
