package uk.gov.nationalarchives.tdr.transfer.service.services.management

import cats.effect.IO
import cats.implicits._
import org.typelevel.log4cats.SelfAwareStructuredLogger
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig.appConfig
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.{AuthorisationError, BackendError}
import uk.gov.nationalarchives.tdr.transfer.service.services.{BaseService, GraphQlApiService, S3Service}
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement.TransferManagementInput
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages

import java.util.UUID

class TransferManagement(graphQlApiService: GraphQlApiService, messages: Messages, s3Service: S3Service, exportBucket: String)(implicit
    logger: SelfAwareStructuredLogger[IO]
) extends BaseService[TransferManagementInput, Unit] {
  private case class ConsignmentAssets(reference: String, assetIds: List[UUID])

  override def result(input: TransferManagementInput): IO[Either[BackendError, Unit]] = {
    val token = input.token
    def assets(transferId: UUID): IO[ConsignmentAssets] =
      for {
        consignment <- graphQlApiService.getConsignmentForTransferManagement(token, transferId)
        _ <- IO.raiseWhen(!token.transferServiceRoles.contains("transfer_management") && consignment.userid != token.userId)(
          AuthorisationError(s"User ${token.userId} does not own consignment: $transferId")
        )
        assetIds <- consignment.files.filter(_.fileType.contains("File")).traverse { file =>
          file.fileMetadata.find(_.name == "AssetId") match {
            case Some(metadata) => IO(UUID.fromString(metadata.value))
            case None           => IO.pure(file.fileId)
          }
        }
      } yield ConsignmentAssets(consignment.consignmentReference, assetIds)

    for {
      consignments <- input.transferIds.distinct.traverse(assets)
      _ <- consignments.traverse_ { consignment =>
        for {
          _ <- logger.info(s"Sending ingest-complete events for consignment ${consignment.reference}, ${consignment.assetIds.size} files")
          _ <- consignment.assetIds.traverse_(messages.sendIngestCompleteMessage)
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
