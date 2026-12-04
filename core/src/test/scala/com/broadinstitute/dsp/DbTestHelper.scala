package com.broadinstitute.dsp

import cats.effect.{IO, Resource}
import com.broadinstitute.dsp.DbReaderImplicits._
import doobie.Put
import doobie.implicits._
import doobie.util.transactor.Transactor
import org.broadinstitute.dsde.workbench.google2.{RegionName, ZoneName}
import org.scalatest.Tag

import java.time.Instant

object DbTestHelper {
  implicit val cloudServicePut: Put[CloudService] = Put[String].contramap(cloudService => cloudService.asString)
  val zoneName = ZoneName("us-central1-a")
  val regionName = RegionName("us-central1")

  def yoloTransactor(implicit databaseConfig: DatabaseConfig): Transactor[IO] =
    Transactor.fromDriverManager[IO](
      driver = "com.mysql.cj.jdbc.Driver", // driver classname
      databaseConfig.url,
      databaseConfig.user,
      databaseConfig.password,
      logHandler = None
    )

  def isolatedDbTest(implicit
    xa: Transactor[IO]
  ): Resource[IO, Unit] =
    for {
      _ <- Resource.make(IO.unit)(_ => truncateTables(xa))
    } yield ()

  def insertDiskQuery(disk: Disk, status: String, destroyedDate: Option[String]) = {
    // Leo stores "not destroyed" as its dummy date.
    val destroyedDateInSql = destroyedDate.getOrElse(DbTransactor.leonardoDummyDate)
    sql"""INSERT INTO PERSISTENT_DISK
         (cloudContext, cloudProvider, zone, name, googleId, samResourceId, status, creator, createdDate, destroyedDate, dateAccessed, sizeGb, type, blockSizeBytes, serviceAccount, formattedBy)
         VALUES (${disk.cloudContext.asString}, ${disk.cloudContext.cloudProvider}, ${disk.zone}, ${disk.diskName}, "fakeGoogleId", "fakeSamResourceId", ${status}, "fake@broadinstitute.org", now(),
         $destroyedDateInSql, now(), 50, "Standard", "4096", "pet@broadinsitute.org", "GCE")
         """.update
  }

  def insertDisk(disk: Disk, status: String = "Ready", destroyedDate: Option[String] = None)(implicit
    xa: Transactor[IO]
  ): IO[Long] =
    insertDiskQuery(disk, status: String, destroyedDate).withUniqueGeneratedKeys[Long]("id").transact(xa)

  def insertRuntime(runtime: Runtime,
                    runtimeConfigId: Long,
                    createdDate: Instant = Instant.now(),
                    dateAccessed: Instant = Instant.now()
  )(implicit
    xa: Transactor[IO]
  ): IO[Long] =
    sql"""INSERT INTO CLUSTER
         (runtimeName,
         cloudContext,
         cloudProvider,
         operationName,
         status,
         hostIp,
         createdDate,
         destroyedDate,
         initBucket,
         creator,
         serviceAccount,
         stagingBucket,
         dateAccessed,
         autopauseThreshold,
         defaultClientId,
         kernelFoundBusyDate,
         welderEnabled,
         internalId,
         runtimeConfigId)
         VALUES (
         ${runtime.runtimeName},
         ${runtime.cloudContext.asString},
         ${runtime.cloudContext.cloudProvider},
         "op1",
         ${runtime.status},
         "fakeIp",
         $createdDate,
         now(),
         "gs://initBucket",
         "fake@broadinstitute.org",
         "pet@broadinstitute.org",
         "stagingBucket",
         $dateAccessed,
         30,
         "clientId",
         now(),
         true,
         "internalId",
         $runtimeConfigId)
         """.update.withUniqueGeneratedKeys[Long]("id").transact(xa)

  def insertRuntimeConfig(cloudService: CloudService, dateAccessed: Instant = Instant.now())(implicit
    xa: Transactor[IO]
  ): IO[Long] = {
    val zone = if (cloudService == CloudService.Gce) Some(zoneName.value) else None
    val region = if (cloudService == CloudService.Dataproc) Some(regionName.value) else None
    sql"""INSERT INTO RUNTIME_CONFIG
         (cloudService,
          machineType,
          diskSize,
          numberOfWorkers,
          dateAccessed,
          bootDiskSize,
          zone,
          region
         )
         VALUES (
         ${cloudService},
         "n1-standard-4",
         100,
         0,
         $dateAccessed,
         30,
         ${zone},
         ${region}
         )
         """.update.withUniqueGeneratedKeys[Long]("id").transact(xa)
  }

  def insertApp(appName: String,
                diskId: Long,
                cloudContext: Option[CloudContext],
                status: String = "RUNNING",
                createdDate: Instant = Instant.now(),
                destroyedDate: Instant = Instant.now()
  )(implicit
    xa: Transactor[IO]
  ): IO[Long] = {
    val cloudProvider = cloudContext.map(_.cloudProvider)
    val cloudContextInSql = cloudContext.map(_.asString)
    sql"""INSERT INTO APP
         (appType, appName, status, samResourceId, creator, createdDate, destroyedDate, dateAccessed, namespace, diskId, customEnvironmentVariables, googleServiceAccount, kubernetesServiceAccount, chart, `release`, cloudProvider, cloudContext, machineType)
         VALUES ("GALAXY", ${appName}, ${status}, "samId", "fake@broadinstitute.org", ${createdDate}, ${destroyedDate}, now(), ${appName + "-ns"}, ${diskId}, "", "gsa", "ksa", "chart1", "release1", ${cloudProvider}, ${cloudContextInSql}, "n1-standard-4")
         """.update.withUniqueGeneratedKeys[Long]("id").transact(xa)
  }

  def getAppDiskId(id: Long)(implicit xa: Transactor[IO]): IO[Option[Long]] =
    sql"""
         SELECT diskId FROM APP where id = ${id}
         """.query[Option[Long]].unique.transact(xa)

  def insertAppUsage(appId: Long)(implicit
    xa: Transactor[IO]
  ): IO[Int] =
    sql"""
        INSERT INTO APP_USAGE (appId, startTime, stopTime) values (${appId}, "2023-09-28 17:24:29.568559", "1970-01-01 00:00:01.000000")
       """.update.run.transact(xa)

  def getDiskStatus(diskId: Long)(implicit xa: Transactor[IO]): IO[String] =
    sql"""
         SELECT status FROM PERSISTENT_DISK where id = ${diskId}
         """.query[String].unique.transact(xa)

  def getAppUsageStopTime(appId: Long)(implicit xa: Transactor[IO]): IO[Instant] =
    sql"""
         SELECT stopTime FROM APP_USAGE where appId = ${appId}
         """.query[Instant].unique.transact(xa)

  def getAppDateAccessed(id: Long)(implicit xa: Transactor[IO]): IO[Instant] =
    sql"""
         SELECT dateAccessed FROM APP where id = ${id}
         """.query[Instant].unique.transact(xa)

  def getAppStatus(id: Long)(implicit xa: Transactor[IO]): IO[String] =
    sql"""
         SELECT status FROM APP where id = ${id}
         """.query[String].unique.transact(xa)

  def getRuntimeStatus(id: Long)(implicit xa: Transactor[IO]): IO[String] =
    sql"""
         SELECT status FROM CLUSTER where id = ${id}
         """.query[String].unique.transact(xa)

  def getRuntimeError(runtimeId: Long)(implicit xa: Transactor[IO]): IO[RuntimeError] =
    sql"""
         SELECT errorCode, errorMessage FROM CLUSTER_ERROR where clusterId = ${runtimeId}
         """.query[RuntimeError].unique.transact(xa)

  def getPdIdFromRuntimeConfig(id: Long)(implicit xa: Transactor[IO]): IO[Option[Long]] =
    sql"""
         SELECT persistentDiskId FROM RUNTIME_CONFIG where id = ${id}
         """.query[Option[Long]].unique.transact(xa)

  private def truncateTables(xa: Transactor[IO]): IO[Unit] = {
    val res = for {
      _ <- sql"Delete from APP_USAGE".update.run
      _ <- sql"Delete from APP".update.run
      _ <- sql"Delete from PERSISTENT_DISK".update.run
      _ <- sql"Delete from CLUSTER_ERROR".update.run
      _ <- sql"Delete from CLUSTER".update.run
      _ <- sql"Delete from RUNTIME_CONFIG".update.run
    } yield ()
    res.transact(xa)
  }
}

final case class RuntimeError(errorCode: Option[Int], errorMessage: String)

object DbTest extends Tag("cronJobs.dbTest")
