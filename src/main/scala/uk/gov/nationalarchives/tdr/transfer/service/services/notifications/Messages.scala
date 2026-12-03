package uk.gov.nationalarchives.tdr.transfer.service.services.notifications

import cats.effect.IO
import io.circe.{Encoder, Json}
import io.circe.generic.semiauto.deriveEncoder
import io.circe.syntax.EncoderOps
import org.typelevel.log4cats.SelfAwareStructuredLogger
import software.amazon.awssdk.services.sqs.SqsClient
import software.amazon.awssdk.services.sqs.model.SendMessageResponse
import uk.gov.nationalarchives.aws.utils.sqs.SQSClients.sqs
import uk.gov.nationalarchives.aws.utils.sqs.SQSUtils
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages.{AggregateProcessingEvent, IngestCompleteMessage, IngestCompleteMessageType}

import java.util.UUID

class Messages(sqsUtils: SQSUtils, sqsConfig: ApplicationConfig.Sqs)(implicit logger: SelfAwareStructuredLogger[IO]) {
  implicit val aggregateProcessingMessageEncoder: Encoder[AggregateProcessingEvent] = deriveEncoder[AggregateProcessingEvent]

  def sendAggregateProcessingEventMessage(transferId: UUID, message: AggregateProcessingEvent): IO[SendMessageResponse] = {
    val queueUrl = sqsConfig.aggregateProcessingQueueUrl
    val messageBody = message.asJson.toString()
    for {
      _ <- logger.info(s"Sending aggregate processing event message for transfer: $transferId")
      response <- IO.delay(sendMessage(queueUrl, messageBody))
    } yield response
  }

  def sendIngestCompleteMessage(event: IngestCompleteMessage): IO[SendMessageResponse] = {
    val message = Json.obj(
      "properties" -> Json.obj("messageType" -> Json.fromString(IngestCompleteMessageType)),
      "parameters" -> Json.fromFields(
        List(
          "assetId" -> Json.fromString(event.assetId.toString),
          "userId" -> Json.fromString(event.userId.toString),
          "consignmentId" -> Json.fromString(event.consignmentId.toString),
          "fileId" -> Json.fromString(event.fileId.toString)
        ) ++ event.assetSource.map(source => "assetSource" -> Json.fromString(source))
      )
    )
    for {
      _ <- logger.info(s"Sending ingest complete event for asset: ${event.assetId}")
      response <- IO.blocking(sendMessage(sqsConfig.externalEventHandlingQueueUrl, message.noSpaces))
    } yield response
  }

  private def sendMessage(queueUrl: String, messageBody: String): SendMessageResponse = {
    sqsUtils.send(queueUrl, messageBody)
  }
}

object Messages {
  private val IngestCompleteMessageType = "preserve.digital.asset.ingest.complete"
  private val sqsConfig = ApplicationConfig.appConfig.sqs
  private val sqsClient: SqsClient = sqs(sqsConfig.endpoint)
  case class IngestCompleteMessage(assetId: UUID, userId: UUID, consignmentId: UUID, fileId: UUID, assetSource: Option[String])
  case class AggregateProcessingEvent(
      metadataSourceBucket: String,
      metadataSourceObjectPrefix: String,
      dataLoadErrors: Boolean = false,
      ignoreSiteName: Boolean = false,
      loadedNumberOfFiles: Int,
      recordsSourceBucket: String,
      recordsSourceObjectPrefix: String
  )
  val sqsUtils: SQSUtils = SQSUtils(sqsClient)
  def apply()(implicit logger: SelfAwareStructuredLogger[IO]) = new Messages(sqsUtils, sqsConfig)(logger)
}
