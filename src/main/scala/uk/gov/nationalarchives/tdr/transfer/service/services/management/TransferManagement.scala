package uk.gov.nationalarchives.tdr.transfer.service.services.management

import cats.effect.IO
import cats.implicits._
import org.typelevel.log4cats.SelfAwareStructuredLogger
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.ExportType
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues.CompletedValue
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig.appConfig
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.{BackendError, TransferStateError}
import uk.gov.nationalarchives.tdr.transfer.service.services.{BaseService, GraphQlApiService, S3Service}
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement.TransferManagementInput
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages.IngestCompleteMessage

import java.util.UUID

class TransferManagement(graphQlApiService: GraphQlApiService, messages: Messages, s3Service: S3Service, exportBucket: String)(implicit
    logger: SelfAwareStructuredLogger[IO]
) extends BaseService[TransferManagementInput, Unit] {
  private case class ConsignmentAssets(reference: String, events: List[IngestCompleteMessage])

  private def checkExportCompleted(token: Token, transferId: UUID): IO[Unit] =
    for {
      statuses <- graphQlApiService.consignmentState(token, transferId)
      _ <- IO.raiseWhen(!statuses.exists(status => status.statusType == ExportType.id && status.value == CompletedValue.value))(
        TransferStateError(s"Consignment $transferId has not been successfully exported")
      )
    } yield ()

  override def result(input: TransferManagementInput): IO[Either[BackendError, Unit]] = {
    val token = input.token
    def assets(transferId: UUID): IO[ConsignmentAssets] =
      for {
        consignment <- graphQlApiService.getConsignmentExport(token, transferId)
        assetSource = consignment.consignmentMetadata.find(_.propertyName == "SourceSystem").map(_.value).filter(_.trim.nonEmpty)
        _ <-
          if (assetSource.isEmpty) logger.warn(s"SourceSystem metadata missing or empty for consignment $transferId; omitting assetSource from ingest-complete events")
          else IO.unit
        events <- consignment.files.filter(_.fileType.contains("File")).traverse { file =>
          val assetId = file.fileMetadata.find(_.name == "AssetId") match {
            case Some(metadata) => IO(UUID.fromString(metadata.value))
            case None           => IO.pure(file.fileId)
          }
          assetId.map(id => IngestCompleteMessage(id, consignment.userid, transferId, file.fileId, assetSource))
        }
      } yield ConsignmentAssets(consignment.consignmentReference, events)

    val transferIds = input.transferIds.distinct
    for {
      _ <- transferIds.traverse_(checkExportCompleted(token, _))
      consignments <- transferIds.traverse(assets)
      _ <- consignments.traverse_ { consignment =>
        for {
          _ <- logger.info(s"Sending ingest-complete events for consignment ${consignment.reference}, ${consignment.events.size} files")
          _ <- consignment.events.traverse_(messages.sendIngestCompleteMessage)
          _ <- logger.info(s"Sent ingest-complete events for consignment ${consignment.reference}")
        } yield ()
      }
      _ <- consignments.traverse_ { consignment =>
        for {
          _ <- logger.info(s"Tagging BagIt package as ingest-complete for consignment ${consignment.reference}")
          _ <- s3Service.tagBagitPackage(exportBucket, consignment.reference)
          _ <- logger.info(s"Tagged BagIt package as ingest-complete for consignment ${consignment.reference}")
        } yield ()
      }
    } yield Right(())
  }
}

object TransferManagement {
  case class TransferManagementInput(token: Token, transferIds: List[UUID])

  def apply()(implicit logger: SelfAwareStructuredLogger[IO]): TransferManagement = {
    new TransferManagement(GraphQlApiService.service, Messages(), S3Service(), appConfig.s3.consignmentExportBucketName)
  }
}
