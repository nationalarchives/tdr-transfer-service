package uk.gov.nationalarchives.tdr.transfer.service.services.dataload

import cats.effect.IO
import org.typelevel.log4cats.SelfAwareStructuredLogger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import software.amazon.awssdk.services.sqs.model.SendMessageResponse
import uk.gov.nationalarchives.tdr.common.utils.objectkeycontext.ObjectCategories.{Metadata, Records}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.{AssetProcessingType, UploadType}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues.{FailedValue, InProgressValue}
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.{BackendError, TransferStateError}
import uk.gov.nationalarchives.tdr.transfer.service.api.model.LoadModel.{LoadCompletion, LoadCompletionResponse}
import uk.gov.nationalarchives.tdr.transfer.service.api.model.SourceSystem.SourceSystemEnum.SourceSystem
import uk.gov.nationalarchives.tdr.transfer.service.services.dataload.DataLoadProcessor.DataLoadProcessorInput
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages.AggregateProcessingEvent
import uk.gov.nationalarchives.tdr.transfer.service.services.{BaseService, GraphQlApiService}

import java.util.UUID

class DataLoadProcessor(messageService: Messages, appConfig: ApplicationConfig.Configuration, graphQlApiService: GraphQlApiService)(implicit
    logger: SelfAwareStructuredLogger[IO]
) extends BaseService[DataLoadProcessorInput, LoadCompletionResponse] {

  private def sendProcessMessage(transferId: UUID, token: Token, sourceSystem: SourceSystem, loadSuccess: Boolean, loadedNumberOfFiles: Int): IO[SendMessageResponse] = {
    val metadataSourceObjectPrefix = s"${token.userId}/$sourceSystem/$transferId/${Metadata.id}"
    val metadataSourceBucket = appConfig.s3.metadataUploadBucketName
    val recordsSourceObjectPrefix = s"${token.userId}/$sourceSystem/$transferId/${Records.id}"
    val recordsSourceBucket = appConfig.s3.recordsUploadBucketName
    val ignoreSiteNameBodies = appConfig.transferConfiguration.ignoreSiteNameBodies.split(";").toSet
    val transferringBodies: Set[String] = token.transferringBodies.getOrElse(Nil).toSet
    val ignoreSiteName = transferringBodies.exists(ignoreSiteNameBodies.contains)

    val eventMessage = AggregateProcessingEvent(
      metadataSourceBucket,
      metadataSourceObjectPrefix,
      !loadSuccess,
      ignoreSiteName = ignoreSiteName,
      loadedNumberOfFiles,
      recordsSourceBucket,
      recordsSourceObjectPrefix
    )
    messageService.sendAggregateProcessingEventMessage(transferId, eventMessage)
  }

  def result(input: DataLoadProcessorInput): IO[Either[BackendError, LoadCompletionResponse]] = {
    val event = input.event
    val token = input.token
    val transferId = event.transferId
    val loadCompletionDetails = event.loadCompletionDetails
    val dataLoadErrors = hasDataLoadErrors(loadCompletionDetails)

    for {
      clientSideErrors <- hasClientSideErrors(transferId, loadCompletionDetails)
      loadSuccess = !dataLoadErrors && !clientSideErrors
      canTriggerProcessing <- graphQlApiService.checkState(token, transferId, AssetProcessingType, InProgressValue)
      result <- canTriggerProcessing match {
        case Left(err) =>
          logger
            .error(err.message)
            .flatMap { _ =>
              IO.raiseError[Either[BackendError, LoadCompletionResponse]](
                TransferStateError(s"State incorrect for triggering asset processing: $transferId")
              )
            }
        case Right(_) =>
          val action =
            if (clientSideErrors)
              graphQlApiService.updateConsignmentStatus(token, transferId, UploadType, FailedValue).void
            else
              sendProcessMessage(transferId, token, event.source, loadSuccess, loadCompletionDetails.loadedNumberFiles).void
          action.as[Either[BackendError, LoadCompletionResponse]](
            Right(LoadCompletionResponse(transferId, loadSuccess))
          )
      }
    } yield result
  }

  private def hasClientSideErrors(
      transferId: UUID,
      details: LoadCompletion
  ): IO[Boolean] =
    if (details.loadErrors.nonEmpty)
      logger
        .info(s"Client side data load error(s) for transfer $transferId: ${details.loadErrors.mkString("; ").trim}")
        .as(true)
    else
      IO.pure(false)

  private def hasDataLoadErrors(loadCompletionDetails: LoadCompletion): Boolean = {
    (loadCompletionDetails.expectedNumberFiles != loadCompletionDetails.loadedNumberFiles) || loadCompletionDetails.loadedNumberFiles < 1
  }
}

object DataLoadProcessor {
  implicit def logger: SelfAwareStructuredLogger[IO] = Slf4jLogger.getLogger[IO]
  private val messageService = Messages()(logger)
  val config: ApplicationConfig.Configuration = ApplicationConfig.appConfig
  case class DataLoadProcessorInput(event: DataLoadProcessorEvent, token: Token)
  case class DataLoadProcessorEvent(source: SourceSystem, transferId: UUID, metadataOnly: Option[Boolean] = None, loadCompletionDetails: LoadCompletion)

  def apply() = new DataLoadProcessor(messageService, config, GraphQlApiService.service)(logger)
}
