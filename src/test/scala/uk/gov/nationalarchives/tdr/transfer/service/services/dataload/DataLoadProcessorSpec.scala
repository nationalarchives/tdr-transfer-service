package uk.gov.nationalarchives.tdr.transfer.service.services.dataload

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.scalatest.prop.{TableDrivenPropertyChecks, TableFor2, TableFor7}
import software.amazon.awssdk.services.sqs.model.SendMessageResponse
import uk.gov.nationalarchives.tdr.common.utils.statecontrol.{StateChangeException, ValidStateChange}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.{AssetProcessingType, StatusType, UploadType}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues._
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig.ErrorMessagePatterns
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.TransferStateError
import uk.gov.nationalarchives.tdr.transfer.service.api.model.LoadModel.{LoadCompletion, LoadCompletionResponse, LoadError}
import uk.gov.nationalarchives.tdr.transfer.service.api.model.SourceSystem.SourceSystemEnum
import uk.gov.nationalarchives.tdr.transfer.service.services.GraphQlApiService
import uk.gov.nationalarchives.tdr.transfer.service.services.dataload.DataLoadProcessor.{DataLoadProcessorEvent, DataLoadProcessorInput}
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages.AggregateProcessingEvent
import uk.gov.nationalarchives.tdr.transfer.service.{ApplicationConfig, BaseSpec}

import java.util.UUID

class DataLoadProcessorSpec extends BaseSpec with TableDrivenPropertyChecks {
  val userId: UUID = UUID.randomUUID()
  val transferId: UUID = UUID.fromString("6e3b76c4-1745-4467-8ac5-b4dd736e1b3e")
  val mockKeycloakToken: Token = mock[Token]
  val mockConfig: ApplicationConfig.Configuration = mock[ApplicationConfig.Configuration]
  val mockS3Config: ApplicationConfig.S3 = mock[ApplicationConfig.S3]
  val mockTransferConfig: ApplicationConfig.TransferConfiguration = mock[ApplicationConfig.TransferConfiguration]
  val mockGraphQlApiService: GraphQlApiService = mock[GraphQlApiService]

  val noErrors = LoadCompletion(2, 2)
  val dataLoadErrorsOnly = LoadCompletion(2, 1)
  val clientSideErrorsOnly = LoadCompletion(2, 2, Set(LoadError("client side error")))
  val allErrors = LoadCompletion(2, 1, Set(LoadError("client side error")))

  val successResponse = LoadCompletionResponse(transferId, success = true)
  val noSuccessResponse = LoadCompletionResponse(transferId, success = false)

  val stateCorrectScenarios: TableFor7[String, LoadCompletion, Boolean, LoadCompletionResponse, Int, Int, Int] = Table(
    (
      "Scenario",
      "Load Completion Details",
      "Expected Data Load Errors",
      "Expected Load Completion Response",
      "Expected Number of SNS Messages",
      "Expected Number of Loaded Files",
      "Expected Number of Status Updates"
    ),
    ("transfer state correct and no errors", noErrors, false, successResponse, 1, 2, 0),
    ("transfer state correct with data load errors", dataLoadErrorsOnly, true, noSuccessResponse, 1, 1, 0),
    ("transfer state correct with client side errors", clientSideErrorsOnly, false, noSuccessResponse, 0, 1, 1),
    ("transfer state correct with client side and data load errors", allErrors, true, noSuccessResponse, 0, 1, 1)
  )

  forAll(stateCorrectScenarios) {
    (
        scenario,
        loadCompletionDetails,
        expectedDataLoadErrors,
        expectedLoadResponse,
        expectedNumberSnsMessages,
        expectedNumberOfLoadedFiles,
        expectedNumberOfStatusUpdate
    ) =>
      {
        "'trigger' function" should s"send correct aggregate processing SQS event message and return the correct result for $scenario" in {
          reset(mockGraphQlApiService)
          val mockMessageService = mock[Messages]
          val sqsEffectWasRun = new java.util.concurrent.atomic.AtomicBoolean(false)
          val transferIdArgumentCaptor: ArgumentCaptor[UUID] = ArgumentCaptor.forClass(classOf[UUID])
          val eventArgumentCaptor: ArgumentCaptor[AggregateProcessingEvent] = ArgumentCaptor.forClass(classOf[AggregateProcessingEvent])

          mockResponses()
          when(mockMessageService.sendAggregateProcessingEventMessage(transferIdArgumentCaptor.capture(), eventArgumentCaptor.capture()))
            .thenReturn(IO.delay {
              sqsEffectWasRun.set(true)
              SendMessageResponse.builder().build()
            })
          when(mockGraphQlApiService.checkState(mockKeycloakToken, transferId, AssetProcessingType, InProgressValue))
            .thenReturn(IO(Right(ValidStateChange())))
          when(mockGraphQlApiService.updateConsignmentStatus(mockKeycloakToken, transferId, UploadType, FailedValue))
            .thenReturn(IO(Some(1)))

          val processor = new DataLoadProcessor(mockMessageService, mockConfig, mockGraphQlApiService)
          val event = DataLoadProcessorEvent(SourceSystemEnum.SharePoint, transferId, Some(false), loadCompletionDetails)

          val result = processor.result(DataLoadProcessorInput(event, mockKeycloakToken)).unsafeRunSync()

          val sqsEffectRun = expectedNumberSnsMessages != 0

          sqsEffectWasRun.get() shouldBe sqsEffectRun
          result.map(_.transferId) shouldBe Right(expectedLoadResponse.transferId)
          result.map(_.success) shouldBe Right(expectedLoadResponse.success)

          verify(mockMessageService, times(expectedNumberSnsMessages))
            .sendAggregateProcessingEventMessage(any[UUID], any[AggregateProcessingEvent])
          verify(mockGraphQlApiService, times(1)).checkState(any[Token], any[UUID], any[StatusType], any[StatusValue])
          verify(mockGraphQlApiService, times(expectedNumberOfStatusUpdate))
            .updateConsignmentStatus(any[Token], any[UUID], any[StatusType], any[StatusValue])

          if (expectedNumberSnsMessages > 0) {
            transferIdArgumentCaptor.getValue shouldBe transferId
            eventArgumentCaptor.getValue.dataLoadErrors shouldBe expectedDataLoadErrors
            eventArgumentCaptor.getValue.metadataSourceObjectPrefix shouldBe s"$userId/sharepoint/$transferId/metadata"
            eventArgumentCaptor.getValue.metadataSourceBucket shouldBe "source-bucket"
            eventArgumentCaptor.getValue.ignoreSiteName shouldBe false
            eventArgumentCaptor.getValue.loadedNumberOfFiles shouldBe expectedNumberOfLoadedFiles
          }
        }
      }
  }

  val stateIncorrectScenarios: TableFor2[String, LoadCompletion] = Table(
    (
      "Scenario",
      "Load Completion Details"
    ),
    ("upload state not correct and no errors", noErrors),
    ("upload state not correct with client side errors", clientSideErrorsOnly),
    ("upload state not correct with data load errors", dataLoadErrorsOnly),
    ("upload state not correct with client side errors and data load errors", allErrors)
  )

  forAll(stateIncorrectScenarios) {
    (
        scenario,
        loadCompletionDetails
    ) =>
      {
        "'trigger' function" should s"throw transfer state error when $scenario" in {
          reset(mockGraphQlApiService)

          val mockMessageService = mock[Messages]
          val mockErrorMessagePatterns = mock[ErrorMessagePatterns]
          mockResponses()
          when(mockGraphQlApiService.checkState(mockKeycloakToken, transferId, AssetProcessingType, InProgressValue))
            .thenReturn(IO(Left(StateChangeException("state change error"))))
          when(mockConfig.errorMessagePatterns).thenReturn(mockErrorMessagePatterns)
          when(mockErrorMessagePatterns.inCorrectUploadState).thenReturn("Incorrect Upload State")

          val processor = new DataLoadProcessor(mockMessageService, mockConfig, mockGraphQlApiService)
          val event = DataLoadProcessorEvent(SourceSystemEnum.SharePoint, transferId, Some(false), loadCompletionDetails)

          val exception = intercept[TransferStateError] {
            processor.result(DataLoadProcessorInput(event, mockKeycloakToken)).unsafeRunSync()
          }

          exception.message should equal(s"State incorrect for triggering asset processing: $transferId")

          verify(mockMessageService, times(0))
            .sendAggregateProcessingEventMessage(any[UUID], any[AggregateProcessingEvent])
          verify(mockGraphQlApiService, times(1))
            .checkState(any[Token], any[UUID], any[StatusType], any[StatusValue])
          verify(mockGraphQlApiService, times(0))
            .updateConsignmentStatus(any[Token], any[UUID], any[StatusType], any[StatusValue])
        }
      }
  }

  "'trigger' function" should "send aggregate processing SQS event message and return the correct result when ignore site name" in {
    val mockMessageService = mock[Messages]
    val transferIdArgumentCaptor: ArgumentCaptor[UUID] = ArgumentCaptor.forClass(classOf[UUID])
    val eventArgumentCaptor: ArgumentCaptor[AggregateProcessingEvent] = ArgumentCaptor.forClass(classOf[AggregateProcessingEvent])

    mockResponses(ignoreSiteNameBodies = "TDR-BODY1;TDR-BODY2")

    when(mockMessageService.sendAggregateProcessingEventMessage(transferIdArgumentCaptor.capture(), eventArgumentCaptor.capture()))
      .thenReturn(IO(SendMessageResponse.builder().build()))
    when(mockGraphQlApiService.checkState(mockKeycloakToken, transferId, AssetProcessingType, InProgressValue))
      .thenReturn(IO(Right(ValidStateChange())))

    val processor = new DataLoadProcessor(mockMessageService, mockConfig, mockGraphQlApiService)
    val event = DataLoadProcessorEvent(SourceSystemEnum.SharePoint, transferId, Some(false), noErrors)

    val result = processor.result(DataLoadProcessorInput(event, mockKeycloakToken)).unsafeRunSync()
    result.map(_.transferId) shouldBe Right(transferId)
    result.map(_.success) shouldBe Right(true)

    transferIdArgumentCaptor.getValue shouldBe transferId
    eventArgumentCaptor.getValue.dataLoadErrors shouldBe false
    eventArgumentCaptor.getValue.metadataSourceObjectPrefix shouldBe s"$userId/sharepoint/$transferId/metadata"
    eventArgumentCaptor.getValue.metadataSourceBucket shouldBe "source-bucket"
    eventArgumentCaptor.getValue.ignoreSiteName shouldBe true
  }

  private def mockResponses(ignoreSiteNameBodies: String = ""): Unit = {
    when(mockConfig.s3).thenReturn(mockS3Config)
    when(mockConfig.transferConfiguration).thenReturn(mockTransferConfig)
    when(mockS3Config.metadataUploadBucketName).thenReturn("source-bucket")
    when(mockTransferConfig.ignoreSiteNameBodies).thenReturn(ignoreSiteNameBodies)
    when(mockKeycloakToken.userId).thenReturn(userId)
    when(mockKeycloakToken.transferringBodies).thenReturn(Some(List("TDR-BODY2")))
  }
}
