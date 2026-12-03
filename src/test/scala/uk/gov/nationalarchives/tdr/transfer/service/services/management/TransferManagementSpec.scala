package uk.gov.nationalarchives.tdr.transfer.service.services.management

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import graphql.codegen.GetConsignmentExport.{getConsignmentForExport => query}
import graphql.codegen.GetConsignmentStatus.getConsignmentStatus.GetConsignment.ConsignmentStatuses
import org.mockito.ArgumentMatchers.any
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.{ExportType, UploadType}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues.{CompletedValue, CompletedWithIssuesValue, FailedValue, InProgressValue}
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.BaseSpec
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.{AuthorisationError, TransferStateError}
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement.TransferManagementInput
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages.IngestCompleteMessage
import uk.gov.nationalarchives.tdr.transfer.service.services.{GraphQlApiService, S3Service}

import java.util.UUID

class TransferManagementSpec extends BaseSpec {
  private val client = mock[GraphQlApiService]
  private val messages = mock[Messages]
  private val s3 = mock[S3Service]
  private val bucket = "export-bucket"
  private val token = mock[Token]
  private val userId = UUID.randomUUID()
  private val firstConsignmentId = UUID.randomUUID()
  private val secondConsignmentId = UUID.randomUUID()
  private val assetId = UUID.randomUUID()
  private val fileId = UUID.randomUUID()
  private val assetFileId = UUID.randomUUID()

  private def consignment(userId: UUID): query.GetConsignment = {
    val consignment = mock[query.GetConsignment]
    val file = mock[query.GetConsignment.Files]
    val consignmentFile = mock[query.GetConsignment.Files]
    val folder = mock[query.GetConsignment.Files]
    val metadata = mock[query.GetConsignment.Files.FileMetadata]
    when(metadata.name).thenReturn("AssetId")
    when(metadata.value).thenReturn(assetId.toString)
    when(file.fileType).thenReturn(Some("File"))
    when(file.fileId).thenReturn(assetFileId)
    when(file.fileMetadata).thenReturn(List(metadata))
    when(consignmentFile.fileType).thenReturn(Some("File"))
    when(consignmentFile.fileId).thenReturn(fileId)
    when(consignmentFile.fileMetadata).thenReturn(Nil)
    when(folder.fileType).thenReturn(Some("Folder"))
    when(consignment.userid).thenReturn(userId)
    when(consignment.consignmentReference).thenReturn("TDR-2025-TEST")
    when(consignment.files).thenReturn(List(file, consignmentFile, folder))
    consignment
  }

  private def stubResponses(responses: query.GetConsignment*): Unit =
    when(client.getConsignmentExport(any[Token], any[UUID]))
      .thenReturn(IO.pure(responses.head), responses.tail.map(IO.pure): _*)

  override def beforeEach(): Unit = {
    super.beforeEach()
    reset(client, messages, token, s3)
    when(token.userId).thenReturn(userId)
    when(token.transferServiceRoles).thenReturn(Set.empty)
    val status = mock[ConsignmentStatuses]
    when(status.statusType).thenReturn(ExportType.id)
    when(status.value).thenReturn(CompletedValue.value)
    when(client.consignmentState(any[Token], any[UUID])).thenReturn(IO.pure(List(status)))
    when(messages.sendIngestCompleteMessage(any[IngestCompleteMessage])).thenReturn(IO.pure(null))
    when(s3.tagBagitPackage(any[String], any[String])).thenReturn(IO.unit)
  }

  "result" should "send one event per file using persisted and legacy asset IDs, excluding folders" in {
    stubResponses(consignment(userId))
    new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId, firstConsignmentId))).unsafeRunSync() shouldBe Right(())
    verify(messages).sendIngestCompleteMessage(IngestCompleteMessage(assetId, userId, firstConsignmentId, assetFileId))
    verify(messages).sendIngestCompleteMessage(IngestCompleteMessage(fileId, userId, firstConsignmentId, fileId))
    verify(messages, times(2)).sendIngestCompleteMessage(any[IngestCompleteMessage])
    verify(s3).tagBagitPackage(bucket, "TDR-2025-TEST")
  }

  it should "process a consignment owned by another user when the user has the data_load_access role" in {
    when(token.transferServiceRoles).thenReturn(Set("data_load_access"))
    val ownerId = UUID.randomUUID()
    stubResponses(consignment(ownerId))
    new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId))).unsafeRunSync() shouldBe Right(())
    verify(messages).sendIngestCompleteMessage(IngestCompleteMessage(assetId, ownerId, firstConsignmentId, assetFileId))
  }

  it should "check every distinct export status before retrieving any consignment" in {
    stubResponses(consignment(userId), consignment(userId))
    new TransferManagement(client, messages, s3, bucket)
      .result(TransferManagementInput(token, List(firstConsignmentId, secondConsignmentId, firstConsignmentId)))
      .unsafeRunSync() shouldBe Right(())

    val order = org.mockito.Mockito.inOrder(client)
    order.verify(client).consignmentState(token, firstConsignmentId)
    order.verify(client).consignmentState(token, secondConsignmentId)
    order.verify(client).getConsignmentExport(token, firstConsignmentId)
    order.verify(client).getConsignmentExport(token, secondConsignmentId)
    verify(client, times(2)).consignmentState(any[Token], any[UUID])
    verify(messages).sendIngestCompleteMessage(IngestCompleteMessage(assetId, userId, firstConsignmentId, assetFileId))
    verify(messages).sendIngestCompleteMessage(IngestCompleteMessage(assetId, userId, secondConsignmentId, assetFileId))
  }

  it should "reject a batch before retrieving files when at least one export has not been completed" in {
    val status = mock[ConsignmentStatuses]
    when(status.statusType).thenReturn(ExportType.id)
    when(status.value).thenReturn(InProgressValue.value)
    when(client.consignmentState(any[Token], org.mockito.ArgumentMatchers.eq(secondConsignmentId))).thenReturn(IO.pure(List(status)))
    val error = intercept[TransferStateError] {
      new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId, secondConsignmentId))).unsafeRunSync()
    }
    error.message shouldBe s"Consignment $secondConsignmentId has not been successfully exported"
    verify(client, never).getConsignmentExport(any[Token], any[UUID])
    verify(messages, never).sendIngestCompleteMessage(any[IngestCompleteMessage])
    verify(s3, never).tagBagitPackage(any[String], any[String])
  }

  it should "reject missing, failed and completed-with-issues export statuses" in {
    val status = mock[ConsignmentStatuses]
    val upload = mock[ConsignmentStatuses]
    when(upload.statusType).thenReturn(UploadType.id)
    when(upload.value).thenReturn(CompletedValue.value)
    when(status.statusType).thenReturn(ExportType.id)
    List(None, Some(FailedValue.value), Some(CompletedWithIssuesValue.value)).foreach { value =>
      val statuses = value.toList.map { v =>
        when(status.value).thenReturn(v)
        status
      }
      when(client.consignmentState(any[Token], any[UUID])).thenReturn(IO.pure(upload :: statuses))
      intercept[TransferStateError] {
        new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId))).unsafeRunSync()
      }
    }
    verify(client, never).getConsignmentExport(any[Token], any[UUID])
    verify(messages, never).sendIngestCompleteMessage(any[IngestCompleteMessage])
    verify(s3, never).tagBagitPackage(any[String], any[String])
  }

  it should "propagate failures retrieving export status without processing the batch" in {
    when(client.consignmentState(any[Token], any[UUID])).thenReturn(IO.raiseError(new RuntimeException("status unavailable")))
    val error = intercept[RuntimeException] {
      new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId))).unsafeRunSync()
    }
    error.getMessage shouldBe "status unavailable"
    verify(client, never).getConsignmentExport(any[Token], any[UUID])
    verify(messages, never).sendIngestCompleteMessage(any[IngestCompleteMessage])
    verify(s3, never).tagBagitPackage(any[String], any[String])
  }

  it should "not send any messages if a consignment retrieval fails" in {
    val firstData = consignment(userId)
    when(client.getConsignmentExport(any[Token], any[UUID]))
      .thenReturn(IO.pure(firstData), IO.raiseError(AuthorisationError("Access denied")))
    intercept[AuthorisationError] {
      new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId, secondConsignmentId))).unsafeRunSync()
    }
    verify(messages, never).sendIngestCompleteMessage(any[IngestCompleteMessage])
    verify(s3, never).tagBagitPackage(any[String], any[String])
  }

  it should "reject requests with GraphQL authorisation error, even when data is returned" in {
    when(client.getConsignmentExport(any[Token], any[UUID])).thenReturn(IO.raiseError(AuthorisationError("Access denied")))
    intercept[AuthorisationError] {
      new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId))).unsafeRunSync()
    }
    verify(messages, never).sendIngestCompleteMessage(any[IngestCompleteMessage])
    verify(s3, never).tagBagitPackage(any[String], any[String])
  }

  it should "propagate a queue failure without reporting success" in {
    stubResponses(consignment(userId))
    when(messages.sendIngestCompleteMessage(any[IngestCompleteMessage])).thenReturn(IO.raiseError(new RuntimeException("queue unavailable")))
    val error = intercept[RuntimeException] {
      new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId))).unsafeRunSync()
    }
    error.getMessage shouldBe "queue unavailable"
    verify(s3, never).tagBagitPackage(any[String], any[String])
  }

  it should "propagate failures tagging the BagIt package" in {
    stubResponses(consignment(userId))
    when(s3.tagBagitPackage(bucket, "TDR-2025-TEST")).thenReturn(IO.raiseError(new RuntimeException("tagging failed")))
    val error = intercept[RuntimeException] {
      new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId))).unsafeRunSync()
    }
    error.getMessage shouldBe "tagging failed"
    verify(messages).sendIngestCompleteMessage(IngestCompleteMessage(assetId, userId, firstConsignmentId, assetFileId))
  }

  it should "tag each authorised consignment even when it contains no files" in {
    val data = consignment(userId)
    when(data.files).thenReturn(Nil)
    stubResponses(data)
    new TransferManagement(client, messages, s3, bucket).result(TransferManagementInput(token, List(firstConsignmentId))).unsafeRunSync() shouldBe Right(())
    verify(s3).tagBagitPackage(bucket, "TDR-2025-TEST")
    verify(messages, never).sendIngestCompleteMessage(any[IngestCompleteMessage])
  }

  it should "tag each distinct consignment's BagIt package" in {
    val firstData = consignment(userId)
    val secondData = consignment(userId)
    when(secondData.consignmentReference).thenReturn("TDR-2025-SECOND")
    stubResponses(firstData, secondData)

    new TransferManagement(client, messages, s3, bucket)
      .result(TransferManagementInput(token, List(firstConsignmentId, secondConsignmentId, firstConsignmentId)))
      .unsafeRunSync() shouldBe Right(())

    verify(s3).tagBagitPackage(bucket, "TDR-2025-TEST")
    verify(s3).tagBagitPackage(bucket, "TDR-2025-SECOND")
    verify(s3, times(2)).tagBagitPackage(any[String], any[String])
  }
}
