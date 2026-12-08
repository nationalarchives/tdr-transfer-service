package uk.gov.nationalarchives.tdr.transfer.service.services.dataload

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import graphql.codegen.GetConsignmentStatus.getConsignmentStatus.GetConsignment.ConsignmentStatuses
import org.mockito.ArgumentCaptor
import org.mockito.ArgumentMatchers.any
import org.mockito.invocation.InvocationOnMock
import org.scalatest.prop.{TableDrivenPropertyChecks, TableFor6, TableFor9}
import software.amazon.awssdk.services.sqs.model.SendMessageResponse
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.{AssetProcessingType, ClientChecksType, StatusType, UploadType}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues._
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.TransferStateError
import uk.gov.nationalarchives.tdr.transfer.service.api.model.LoadModel.{LoadCompletion, LoadCompletionResponse, LoadError}
import uk.gov.nationalarchives.tdr.transfer.service.api.model.SourceSystem.SourceSystemEnum
import uk.gov.nationalarchives.tdr.transfer.service.services.GraphQlApiService
import uk.gov.nationalarchives.tdr.transfer.service.services.dataload.DataLoadProcessor.{DataLoadProcessorEvent, DataLoadProcessorInput}
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages.AggregateProcessingEvent
import uk.gov.nationalarchives.tdr.transfer.service.{ApplicationConfig, BaseSpec}

import java.time.{LocalDateTime, ZoneId, ZonedDateTime}
import java.util.UUID

class DataLoadProcessorSpec extends BaseSpec with TableDrivenPropertyChecks {
  private val someDateTime: ZonedDateTime = ZonedDateTime.of(LocalDateTime.of(2022, 3, 10, 1, 0), ZoneId.systemDefault())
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

  private val correctTransferStatuses = List(
    ConsignmentStatuses(UUID.randomUUID(), transferId, UploadType.id, InProgressValue.value, someDateTime, None),
    ConsignmentStatuses(UUID.randomUUID(), transferId, ClientChecksType.id, InProgressValue.value, someDateTime, None)
  )

  val successResponse = LoadCompletionResponse(transferId, success = true)
  val noSuccessResponse = LoadCompletionResponse(transferId, success = false)

  val stateCorrectScenarios: TableFor9[String, LoadCompletion, Boolean, LoadCompletionResponse, StatusValue, Int, Int, Int, StatusValue] = Table(
    (
      "Scenario",
      "Load Completion Details",
      "Expected Data Load Errors",
      "Expected Load Completion Response",
      "Updated Upload Status Value",
      "Expected Number of SNS Messages",
      "Expected Number of Update State Calls",
      "Expected Number of Loaded Files",
      "Expected Asset Processing Status Value"
    ),
    ("transfer state correct and no errors", noErrors, false, successResponse, CompletedValue, 1, 1, 2, InProgressValue),
    ("transfer state correct with data load errors", dataLoadErrorsOnly, true, noSuccessResponse, FailedValue, 1, 1, 1, FailedValue),
    ("transfer state correct with client side errors", clientSideErrorsOnly, false, noSuccessResponse, FailedValue, 0, 1, 1, InProgressValue),
    ("transfer state correct with client side and data load errors", allErrors, true, noSuccessResponse, FailedValue, 0, 1, 1, FailedValue)
  )

  forAll(stateCorrectScenarios) {
    (
        scenario,
        loadCompletionDetails,
        expectedDataLoadErrors,
        expectedLoadResponse,
        expectedUploadStatusValue,
        expectedNumberSnsMessages,
        expectedNumberOfUpdateStateCalls,
        expectedNumberOfLoadedFiles,
        expectedAssetProcessingStatusValue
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
          when(mockGraphQlApiService.updateState(any[Token], any[UUID], any[StatusType], any[StatusValue])).thenReturn(IO(Some(1)))

          val processor = new DataLoadProcessor(mockMessageService, mockConfig, mockGraphQlApiService)
          val event = DataLoadProcessorEvent(SourceSystemEnum.SharePoint, transferId, Some(false), loadCompletionDetails)

          val result = processor.result(DataLoadProcessorInput(event, mockKeycloakToken)).unsafeRunSync()

          val sqsEffectRun = expectedNumberSnsMessages != 0

          sqsEffectWasRun.get() shouldBe sqsEffectRun
          result.map(_.transferId) shouldBe Right(expectedLoadResponse.transferId)
          result.map(_.success) shouldBe Right(expectedLoadResponse.success)

          verify(mockMessageService, times(expectedNumberSnsMessages)).sendAggregateProcessingEventMessage(any[UUID], any[AggregateProcessingEvent])
          verify(mockGraphQlApiService, times(expectedNumberOfUpdateStateCalls)).updateState(mockKeycloakToken, transferId, UploadType, expectedUploadStatusValue)
          verify(mockGraphQlApiService, times(expectedNumberOfUpdateStateCalls)).updateState(mockKeycloakToken, transferId, AssetProcessingType, expectedAssetProcessingStatusValue)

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

  val stateIncorrectScenarios: TableFor6[String, LoadCompletion, StatusValue, StatusValue, Boolean, Boolean] = Table(
    (
      "Scenario",
      "Load Completion Details",
      "Updated Upload Status Value",
      "Expected Asset Processing Status Value",
      "Upload state incorrect",
      "Asset processing state incorrect"
    ),
    ("upload state not correct and no errors", noErrors, CompletedValue, FailedValue, true, false),
    ("upload state not correct with client side errors", clientSideErrorsOnly, FailedValue, FailedValue, true, false),
    ("upload state not correct with data load errors", dataLoadErrorsOnly, FailedValue, FailedValue, true, false),
    ("upload state not correct with client side errors and data load errors", allErrors, FailedValue, FailedValue, true, false),
    ("asset processing state not correct and no errors", noErrors, CompletedValue, InProgressValue, false, true),
    ("asset processing state not correct with client side errors", clientSideErrorsOnly, FailedValue, InProgressValue, false, true),
    ("asset processing state not correct with data load errors", dataLoadErrorsOnly, FailedValue, FailedValue, false, true),
    ("asset processing state not correct with client side errors and data load errors", allErrors, FailedValue, FailedValue, false, true),
    ("both states not correct and no errors", noErrors, CompletedValue, InProgressValue, true, true),
    ("both states not correct with client side errors", clientSideErrorsOnly, FailedValue, FailedValue, true, true),
    ("both states not correct with data load errors", dataLoadErrorsOnly, FailedValue, FailedValue, true, true),
    ("both states not correct with client side errors and data load errors", allErrors, FailedValue, FailedValue, true, true)
  )

  forAll(stateIncorrectScenarios) {
    (
        scenario,
        loadCompletionDetails,
        expectedUploadStatusValue,
        expectedAssetProcessingStatusValue,
        uploadStateIncorrect,
        assetProcessingStateIncorrect
    ) =>
      {
        "'trigger' function" should s"throw transfer state error when $scenario" in {
          reset(mockGraphQlApiService)

          val mockMessageService = mock[Messages]
          mockResponses()
          val error = TransferStateError("state error message")
          when(mockGraphQlApiService.updateState(any[Token], any[UUID], any[StatusType], any[StatusValue]))
            .thenAnswer((invocation: InvocationOnMock) => {
              invocation.getArgument[StatusType](2) match {
                case UploadType if uploadStateIncorrect                   => IO.raiseError(error)
                case AssetProcessingType if assetProcessingStateIncorrect => IO.raiseError(error)
                case _                                                    => IO(Some(1))
              }
            })

          val assetProcessingUploadCalls = if (uploadStateIncorrect) 0 else 1

          val processor = new DataLoadProcessor(mockMessageService, mockConfig, mockGraphQlApiService)
          val event = DataLoadProcessorEvent(SourceSystemEnum.SharePoint, transferId, Some(false), loadCompletionDetails)

          val exception = intercept[TransferStateError] {
            processor.result(DataLoadProcessorInput(event, mockKeycloakToken)).unsafeRunSync()
          }

          exception.message should equal("state error message")

          verify(mockMessageService, times(0)).sendAggregateProcessingEventMessage(any[UUID], any[AggregateProcessingEvent])
          verify(mockGraphQlApiService, times(1)).updateState(mockKeycloakToken, transferId, UploadType, expectedUploadStatusValue)
          verify(mockGraphQlApiService, times(assetProcessingUploadCalls))
            .updateState(mockKeycloakToken, transferId, AssetProcessingType, expectedAssetProcessingStatusValue)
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
    when(mockGraphQlApiService.consignmentState(mockKeycloakToken, transferId)).thenReturn(IO(correctTransferStatuses))
    when(mockGraphQlApiService.updateState(any[Token], any[UUID], any[StatusType], any[StatusValue])).thenReturn(IO(Some(1)))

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
