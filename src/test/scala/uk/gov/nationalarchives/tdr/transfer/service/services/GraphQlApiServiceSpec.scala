package uk.gov.nationalarchives.tdr.transfer.service.services

import cats.effect.unsafe.implicits.global
import com.github.tomakehurst.wiremock.WireMockServer
import com.github.tomakehurst.wiremock.client.WireMock._
import com.github.tomakehurst.wiremock.core.WireMockConfiguration
import com.nimbusds.oauth2.sdk.token.BearerAccessToken
import graphql.codegen.AddConsignment.addConsignment.AddConsignment
import graphql.codegen.AddConsignment.{addConsignment => ac}
import graphql.codegen.AddOrUpdateConsignmenetMetadata.{addOrUpdateConsignmentMetadata => acm}
import graphql.codegen.GetConsignment.{getConsignment => gc}
import graphql.codegen.GetConsignmentExport.{getConsignmentForExport => exportQuery}
import graphql.codegen.GetConsignmentStatus.getConsignmentStatus.GetConsignment.ConsignmentStatuses
import graphql.codegen.GetConsignmentStatus.getConsignmentStatus.{GetConsignment => consignmentStatus}
import graphql.codegen.GetConsignmentStatus.{getConsignmentStatus => getStatus}
import graphql.codegen.GetConsignmentSummary.getConsignmentSummary.{GetConsignment => consignmentSummary}
import graphql.codegen.GetConsignmentSummary.{getConsignmentSummary => getSummary}
import graphql.codegen.GetConsignments.getConsignments.Consignments
import graphql.codegen.StartUpload.{startUpload => su}
import graphql.codegen.UpdateConsignmentStatus.{updateConsignmentStatus => ucs}
import graphql.codegen.{GetConsignmentStatus, GetConsignmentSummary}
import org.mockito.ArgumentMatchers.any
import sangria.ast.Document
import sttp.client3.{Identity, SttpBackend}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.{AssetProcessingType, ClientChecksType, UploadType}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues.{CompletedValue, InProgressValue}
import uk.gov.nationalarchives.tdr.keycloak.{KeycloakUtils, TdrKeycloakDeployment, Token}
import uk.gov.nationalarchives.tdr.transfer.service.BaseSpec
import uk.gov.nationalarchives.tdr.transfer.service.api.model.SourceSystem.SourceSystemEnum
import uk.gov.nationalarchives.tdr.{GraphQLClient, GraphQlResponse}
import graphql.codegen.GetConsignments.getConsignments.Consignments.Edges.Node
import graphql.codegen.GetConsignments.getConsignments.Consignments.{Edges, PageInfo}
import graphql.codegen.GetConsignments.{getConsignments => gcs}
import org.mockito.scalatest.ResetMocksAfterEachTest
import uk.gov.nationalarchives.tdr.common.utils.statecontrol.{StateChangeException, ValidStateChange}
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.TransferStateError

import java.time.ZonedDateTime
import java.util.UUID
import scala.concurrent.Future
import scala.reflect.ClassTag

class GraphQlApiServiceSpec extends BaseSpec with ResetMocksAfterEachTest {

  val mockKeycloakToken: Token = mock[Token]
  val keycloak: KeycloakUtils = mock[KeycloakUtils]
  val addConsignmentClient: GraphQLClient[ac.Data, ac.Variables] = mock[GraphQLClient[ac.Data, ac.Variables]]
  val consignmentMetadataClient: GraphQLClient[acm.Data, acm.Variables] = mock[GraphQLClient[acm.Data, acm.Variables]]
  val startUploadClient: GraphQLClient[su.Data, su.Variables] = mock[GraphQLClient[su.Data, su.Variables]]
  val existingConsignmentClient: GraphQLClient[getSummary.Data, getSummary.Variables] = mock[GraphQLClient[getSummary.Data, getSummary.Variables]]
  val consignmentStateClient: GraphQLClient[getStatus.Data, getStatus.Variables] = mock[GraphQLClient[getStatus.Data, getStatus.Variables]]
  val getConsignmentClient: GraphQLClient[gc.Data, gc.Variables] = mock[GraphQLClient[gc.Data, gc.Variables]]
  val updateConsignmentStatusClient: GraphQLClient[ucs.Data, ucs.Variables] = mock[GraphQLClient[ucs.Data, ucs.Variables]]
  val consignmentsClient: GraphQLClient[gcs.Data, gcs.Variables] = mock[GraphQLClient[gcs.Data, gcs.Variables]]
  val exportClient: GraphQLClient[exportQuery.Data, exportQuery.Variables] = mock[GraphQLClient[exportQuery.Data, exportQuery.Variables]]
  val consignmentId = "6e3b76c4-1745-4467-8ac5-b4dd736e1b3e"
  val userId: UUID = UUID.fromString("4ab14990-ed63-4615-8336-56fbb9960300")
  val consignmentMetadataData = acm.AddOrUpdateConsignmentMetadata(UUID.fromString(consignmentId), "SourceSystem", SourceSystemEnum.SharePoint.toString)
  val addConsignmentData = AddConsignment(Some(UUID.fromString(consignmentId)), None, "Consignment-Ref")

  "'getAllUserConsignments'" should "return all the user consignments" in {
    val stubbedEdges = List(
      Some(Edges(Node(None, "consignmentRef", None, None, None, Nil, 1), "cursor"))
    )
    val edges = Some(stubbedEdges)
    val response1 = Future(GraphQlResponse[gcs.Data](Some(gcs.Data(Consignments(edges = edges, PageInfo(hasNextPage = true, None), totalPages = None))), Nil))
    val response2 = Future(GraphQlResponse[gcs.Data](Some(gcs.Data(Consignments(edges = edges, PageInfo(hasNextPage = false, None), totalPages = None))), Nil))

    when(consignmentsClient.getResult[Identity](any[BearerAccessToken], any[Document], any[Option[gcs.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]]))
      .thenReturn(response1, response2)

    val response = createService()
      .getAllUserConsignments(mockKeycloakToken)
      .unsafeRunSync()

    response.size shouldBe 2

    verify(consignmentsClient, times(2))
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[gcs.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  "'getAllUserConsignments'" should "throw an exception when consignments call fails" in {
    mockKeycloak()

    when(consignmentsClient.getResult[Identity](any[BearerAccessToken], any[Document], any[Option[gcs.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]]))
      .thenReturn(Future(GraphQlResponse[gcs.Data](None, Nil)))

    val exception = intercept[RuntimeException] {
      createService()
        .getAllUserConsignments(mockKeycloakToken)
        .unsafeRunSync()
    }
    exception.getMessage should equal("Failed to retrieve consignments")

    verify(consignmentsClient, times(1))
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[gcs.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  "'addConsignment'" should "return the consignment id of the created consignment" in {
    mockKeycloak()
    mockAddConsignmentClient(Some(ac.Data(addConsignmentData)))
    mockConsignmentMetadataClient(Some(acm.Data(List(consignmentMetadataData))))

    val response = createService()
      .addConsignment(mockKeycloakToken, SourceSystemEnum.SharePoint)
      .unsafeRunSync()

    response.consignmentid.get shouldBe UUID.fromString(consignmentId)
    response.seriesid shouldBe None
  }

  "'addConsignment'" should "throw an exception when no consignment added" in {
    mockKeycloak()
    mockAddConsignmentClient(None)
    mockConsignmentMetadataClient(Some(acm.Data(List(consignmentMetadataData))))

    when(mockKeycloakToken.userId).thenReturn(userId)

    val exception = intercept[RuntimeException] {
      createService()
        .addConsignment(mockKeycloakToken, SourceSystemEnum.SharePoint)
        .unsafeRunSync()
    }
    exception.getMessage should equal(s"Consignment not added for user 4ab14990-ed63-4615-8336-56fbb9960300")
  }

  "'addConsignment'" should "throw an exception when consignment metadata not added" in {
    mockKeycloak()
    mockAddConsignmentClient(Some(ac.Data(addConsignmentData)))
    mockConsignmentMetadataClient(None)

    when(mockKeycloakToken.userId).thenReturn(userId)

    val exception = intercept[RuntimeException] {
      createService()
        .addConsignment(mockKeycloakToken, SourceSystemEnum.SharePoint)
        .unsafeRunSync()
    }
    exception.getMessage should equal(s"Consignment metadata not added for 6e3b76c4-1745-4467-8ac5-b4dd736e1b3e")
  }

  "'existingConsignment'" should "return consignment details when consignment exists" in {
    val responseData = Some(getSummary.Data(Some(consignmentSummary(Some("series-name"), Some("transferring-body-name"), 1, "consignment-reference"))))
    mockKeycloak()
    mockExistingConsignmentClient(responseData)

    val response =
      createService()
        .existingConsignment(mockKeycloakToken, UUID.fromString(consignmentId))
        .unsafeRunSync()

    response shouldBe responseData.get.getConsignment.get
  }

  "'existingConsignment'" should "throw an exception when consignment does not exist" in {
    mockKeycloak()
    mockExistingConsignmentClient(None)

    val exception = intercept[RuntimeException] {
      createService()
        .existingConsignment(mockKeycloakToken, UUID.fromString(consignmentId))
        .unsafeRunSync()
    }
    exception.getMessage should equal(s"Failed to retrieve summary information for consignment: 6e3b76c4-1745-4467-8ac5-b4dd736e1b3e")
  }

  "'checkState'" should "should return state valid when consignment state correct" in {
    val transferId = UUID.fromString(consignmentId)
    mockKeycloak()

    val updateStatusResponseData = Some(ucs.Data(Some(1)))
    mockUpdateConsignmentStatusClient(updateStatusResponseData)

    val validState = List(
      ConsignmentStatuses(UUID.randomUUID(), transferId, UploadType.id, InProgressValue.value, ZonedDateTime.now(), None),
      ConsignmentStatuses(UUID.randomUUID(), transferId, ClientChecksType.id, InProgressValue.value, ZonedDateTime.now(), None)
    )

    val getStatusesResponseData = Some(getStatus.Data(Some(consignmentStatus(Some(UUID.randomUUID()), Some("series-name"), validState))))
    mockConsignmentStateClient(getStatusesResponseData)

    val response =
      createService()
        .checkState(mockKeycloakToken, UUID.fromString(consignmentId), AssetProcessingType, InProgressValue)
        .unsafeRunSync()

    response shouldBe Right(ValidStateChange())
  }

  "'checkState'" should "should return error when consignment state incorrect" in {
    val transferId = UUID.fromString(consignmentId)
    mockKeycloak()

    val updateStatusResponseData = Some(ucs.Data(Some(1)))
    mockUpdateConsignmentStatusClient(updateStatusResponseData)

    val validState = List(
      ConsignmentStatuses(UUID.randomUUID(), transferId, UploadType.id, CompletedValue.value, ZonedDateTime.now(), None),
      ConsignmentStatuses(UUID.randomUUID(), transferId, ClientChecksType.id, InProgressValue.value, ZonedDateTime.now(), None)
    )

    val getStatusesResponseData = Some(getStatus.Data(Some(consignmentStatus(Some(UUID.randomUUID()), Some("series-name"), validState))))
    mockConsignmentStateClient(getStatusesResponseData)

    val response =
      createService()
        .checkState(mockKeycloakToken, UUID.fromString(consignmentId), AssetProcessingType, InProgressValue)
        .unsafeRunSync()

    response shouldEqual Left(StateChangeException(s"AssetProcessing state change InProgress for $transferId not allowed"))
  }

  "'consignmentState'" should "return consignment state when consignment exists" in {
    val mockConsignmentStatus = mock[ConsignmentStatuses]
    val responseData = Some(getStatus.Data(Some(consignmentStatus(Some(UUID.randomUUID()), Some("series-name"), List(mockConsignmentStatus)))))
    mockKeycloak()
    mockConsignmentStateClient(responseData)

    val response =
      createService()
        .consignmentState(mockKeycloakToken, UUID.fromString(consignmentId))
        .unsafeRunSync()

    response shouldEqual List(mockConsignmentStatus)
  }

  "'consignmentState'" should "throw an exception when consignment state does not exist" in {
    mockKeycloak()
    mockConsignmentStateClient(None)

    val exception = intercept[RuntimeException] {
      createService()
        .consignmentState(mockKeycloakToken, UUID.fromString(consignmentId))
        .unsafeRunSync()
    }
    exception.getMessage should equal(s"Failed to retrieve state for consignment: 6e3b76c4-1745-4467-8ac5-b4dd736e1b3e")
  }

  "'startUpload'" should "return parent folder name if provided" in {
    val startUploadData = "parentFolder"

    mockKeycloak()
    mockStartUploadClient(Some(su.Data(startUploadData)))

    val response =
      createService()
        .startUpload(mockKeycloakToken, UUID.fromString(consignmentId), Some("parentFolder"))
        .unsafeRunSync()

    response shouldBe startUploadData
  }

  "'startUpload'" should "return empty string if no parent folder provided" in {
    mockKeycloak()
    mockStartUploadClient(Some(su.Data("")))

    val response = createService()
      .startUpload(mockKeycloakToken, UUID.fromString(consignmentId))
      .unsafeRunSync()

    response shouldBe ""
  }

  "'startUpload'" should "throw an exception when no consignment added" in {
    mockKeycloak()
    mockStartUploadClient(None)

    val exception = intercept[RuntimeException] {
      createService()
        .startUpload(mockKeycloakToken, UUID.fromString(consignmentId))
        .unsafeRunSync()
    }
    exception.getMessage should equal(s"Load not started for consignment: 6e3b76c4-1745-4467-8ac5-b4dd736e1b3e")
  }

  "'getConsignment'" should "return consignment when consignment exists" in {
    mockKeycloak()
    val consignment = mock[gc.GetConsignment]
    when(consignment.userid).thenReturn(userId)

    mockGetConsignmentClient(Some(gc.Data(Some(consignment))))

    val response = createService()
      .getConsignment(mockKeycloakToken, UUID.fromString(consignmentId))
      .unsafeRunSync()

    response shouldBe consignment
  }

  "'getConsignment'" should "throw an exception when consignment does not exist" in {
    mockKeycloak()
    mockGetConsignmentClient(None)

    val exception = intercept[RuntimeException] {
      createService()
        .getConsignment(mockKeycloakToken, UUID.fromString(consignmentId))
        .unsafeRunSync()
    }
    exception.getMessage should equal(s"Failed to retrieve consignment information for consignment: $consignmentId")
  }

  "'updateConsignmentStatus'" should "update the provided status for a consignment" in {
    val responseData = Some(ucs.Data(Some(1)))
    mockKeycloak()
    mockUpdateConsignmentStatusClient(responseData)

    val response =
      createService()
        .updateConsignmentStatus(mockKeycloakToken, UUID.fromString(consignmentId), UploadType, CompletedValue)
        .unsafeRunSync()

    response.get shouldBe 1
  }

  "'updateConsignmentStatus'" should "throw an exception when update fails" in {
    mockKeycloak()
    mockUpdateConsignmentStatusClient(None)

    val exception = intercept[RuntimeException] {
      createService()
        .updateConsignmentStatus(mockKeycloakToken, UUID.fromString(consignmentId), UploadType, CompletedValue)
        .unsafeRunSync()
    }
    exception.getMessage should equal(s"Unable to update status for consignment: $consignmentId")
  }

  "getConsignmentExport" should "return the consignment using the supplied transfer ID" in {
    val id = UUID.fromString(consignmentId)
    val consignment = mock[exportQuery.GetConsignment]
    val data = exportQuery.Data(Some(consignment))
    when(
      exportClient.getResult[Identity](any[BearerAccessToken], any[Document], any[Option[exportQuery.Variables]])(
        any[SttpBackend[Identity, Any]],
        any[ClassTag[Identity[_]]]
      )
    ).thenReturn(Future.successful(GraphQlResponse(Some(data), Nil)))
    createService().getConsignmentExport(mockKeycloakToken, id).unsafeRunSync() shouldBe consignment
    verify(exportClient).getResult[Identity](
      any[BearerAccessToken],
      org.mockito.ArgumentMatchers.eq(exportQuery.document),
      org.mockito.ArgumentMatchers.eq(Some(exportQuery.Variables(id)))
    )(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  it should "decode file and consignment metadata from the GraphQL response" in {
    val server = new WireMockServer(WireMockConfiguration.options().dynamicPort())
    server.start()
    try {
      val id = UUID.randomUUID()
      val owner = UUID.randomUUID()
      val fileId = UUID.randomUUID()
      val assetId = UUID.randomUUID()
      server.stubFor(post(urlEqualTo("/graphql")).willReturn(okJson(s"""{
        "data": {
          "getConsignment": {
            "userid": "$owner",
            "consignmentReference": "TDR-123",
            "files": [{
              "fileId": "$fileId",
              "fileType": "File",
              "fileMetadata": [{"name": "AssetId", "value": "$assetId"}]
            }],
            "consignmentMetadata": [{"propertyName": "SourceSystem", "value": "SharePoint"}]
          }
        }
      }""")))
      val token = mock[Token]
      when(token.bearerAccessToken).thenReturn(new BearerAccessToken("test-token"))
      val client = new GraphQLClient[exportQuery.Data, exportQuery.Variables](s"${server.baseUrl()}/graphql")
      val service = GraphQlApiService(
        addConsignmentClient,
        consignmentMetadataClient,
        startUploadClient,
        existingConsignmentClient,
        consignmentStateClient,
        getConsignmentClient,
        updateConsignmentStatusClient,
        consignmentsClient,
        client
      )
      val consignment = service.getConsignmentExport(token, id).unsafeRunSync()
      consignment.userid shouldBe owner
      consignment.consignmentReference shouldBe "TDR-123"
      consignment.files.head.fileMetadata.head.value shouldBe assetId.toString
      consignment.consignmentMetadata.head.propertyName shouldBe "SourceSystem"
      consignment.consignmentMetadata.head.value shouldBe "SharePoint"
      server.verify(postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing(id.toString)))
      server.verify(postRequestedFor(urlEqualTo("/graphql")).withRequestBody(containing("consignmentMetadata")).withRequestBody(containing("propertyName")))
    } finally server.stop()
  }

  private def createService(): GraphQlApiService = {
    GraphQlApiService
      .apply(
        addConsignmentClient,
        consignmentMetadataClient,
        startUploadClient,
        existingConsignmentClient,
        consignmentStateClient,
        getConsignmentClient,
        updateConsignmentStatusClient,
        consignmentsClient,
        exportClient
      )
  }

  def mockKeycloak(): Future[BearerAccessToken] = {
    doAnswer(() => Future(new BearerAccessToken("token")))
      .when(keycloak)
      .serviceAccountToken[Identity](any[String], any[String])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]], any[TdrKeycloakDeployment])
  }

  def mockExistingConsignmentClient(response: Option[getSummary.Data]): Future[GraphQlResponse[GetConsignmentSummary.getConsignmentSummary.Data]] = {
    doAnswer(() => Future(GraphQlResponse[getSummary.Data](response, Nil)))
      .when(existingConsignmentClient)
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[getSummary.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  def mockConsignmentStateClient(response: Option[getStatus.Data]): Future[GraphQlResponse[GetConsignmentStatus.getConsignmentStatus.Data]] = {
    doAnswer(() => Future(GraphQlResponse[getStatus.Data](response, Nil)))
      .when(consignmentStateClient)
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[getStatus.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  def mockAddConsignmentClient(response: Option[ac.Data]): Future[GraphQlResponse[ac.Data]] = {
    doAnswer(() => Future(GraphQlResponse[ac.Data](response, Nil)))
      .when(addConsignmentClient)
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[ac.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  def mockConsignmentMetadataClient(response: Option[acm.Data]): Future[GraphQlResponse[acm.Data]] = {
    doAnswer(() => Future(GraphQlResponse[acm.Data](response, Nil)))
      .when(consignmentMetadataClient)
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[acm.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  def mockStartUploadClient(response: Option[su.Data]): Future[GraphQlResponse[su.Data]] = {
    doAnswer(() => Future(GraphQlResponse[su.Data](response, Nil)))
      .when(startUploadClient)
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[su.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  def mockGetConsignmentClient(response: Option[gc.Data]): Future[GraphQlResponse[gc.Data]] = {
    doAnswer(() => Future(GraphQlResponse[gc.Data](response, Nil)))
      .when(getConsignmentClient)
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[gc.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }

  def mockUpdateConsignmentStatusClient(response: Option[ucs.Data]): Future[GraphQlResponse[ucs.Data]] = {
    doAnswer(() => Future(GraphQlResponse[ucs.Data](response, Nil)))
      .when(updateConsignmentStatusClient)
      .getResult[Identity](any[BearerAccessToken], any[Document], any[Option[ucs.Variables]])(any[SttpBackend[Identity, Any]], any[ClassTag[Identity[_]]])
  }
}
