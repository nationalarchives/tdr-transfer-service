package uk.gov.nationalarchives.tdr.transfer.service.api

import cats.effect.IO
import cats.effect.unsafe.implicits.global
import com.comcast.ip4s.Port
import com.github.tomakehurst.wiremock.client.WireMock._
import io.circe.Json
import io.circe.generic.codec.DerivedAsObjectCodec.deriveCodec
import io.circe.syntax._
import org.http4s.circe._
import org.http4s.implicits._
import org.http4s.{Header, Headers, Method, Request, Status, Uri}
import org.mockito.ArgumentMatchers.any
import org.scalatest.matchers.should.Matchers
import org.scalatest.prop.{TableDrivenPropertyChecks, TableFor2}
import org.typelevel.ci.CIString
import software.amazon.awssdk.services.sqs.model.SendMessageResponse
import uk.gov.nationalarchives.aws.utils.sqs.SQSUtils
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.{SeriesType, UploadType}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues.CompletedValue
import uk.gov.nationalarchives.tdr.schema.generated.ExcludedFilenames
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig
import uk.gov.nationalarchives.tdr.transfer.service.TestUtils.{invalidToken, transferServiceUserId, userId, validClientToken, validUserToken}
import uk.gov.nationalarchives.tdr.transfer.service.{ApplicationConfig, TransportLayerSecurity}
import uk.gov.nationalarchives.tdr.transfer.service.api.auth.Authorisation
import uk.gov.nationalarchives.tdr.transfer.service.api.auth.Authorisation.AuthorisationInput
import uk.gov.nationalarchives.tdr.transfer.service.api.controllers.{LoadController, TransferErrorsController, TransferManagementController}
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.{AuthenticationError, AuthorisationError, TransferStateError}
import uk.gov.nationalarchives.tdr.transfer.service.api.model.Common.TransferFunction.Management
import uk.gov.nationalarchives.tdr.transfer.service.api.model.LoadModel._
import uk.gov.nationalarchives.tdr.transfer.service.api.model.SourceSystem.SourceSystemEnum
import uk.gov.nationalarchives.tdr.transfer.service.api.model.TransferErrorResultsModel.TransferErrorsResults
import uk.gov.nationalarchives.tdr.transfer.service.services.{ExternalServicesSpec, GraphQlApiService}
import uk.gov.nationalarchives.tdr.transfer.service.services.dataload.{DataLoadConfiguration, DataLoadInitiation, DataLoadProcessor}
import uk.gov.nationalarchives.tdr.transfer.service.services.errors.TransferErrors
import uk.gov.nationalarchives.tdr.transfer.service.services.errors.TransferErrors.TransferErrorsInput
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement
import uk.gov.nationalarchives.tdr.transfer.service.services.management.TransferManagement.TransferManagementInput
import uk.gov.nationalarchives.tdr.transfer.service.services.notifications.Messages

import java.io.IOException
import java.net.URI
import java.nio.file.{Files, Path}
import java.security.KeyStore
import java.util.UUID
import javax.net.ssl.{HttpsURLConnection, SSLContext, TrustManagerFactory}
import scala.concurrent.duration._

class TransferServiceServerSpec extends ExternalServicesSpec with Matchers with TableDrivenPropertyChecks {
  val transferId = "6e3b76c4-1745-4467-8ac5-b4dd736e1b3e"
  val transferRef = "Consignment-Ref"
  private val invalidTokenExpectedResponse = Json.obj(
    "message" := "Invalid token issuer. Expected 'http://localhost:8000/auth/realms/tdr'"
  )

  private def managementRequest(body: String, bearer: String = validUserToken(transferAdvisorUser = "true").toString): Request[IO] =
    Request[IO](Method.POST, uri"/admin/transfer/management/ingest-complete")
      .withEntity(body)
      .putHeaders(
        Header.Raw(CIString("Authorization"), bearer),
        Header.Raw(CIString("Content-Type"), "application/json")
      )

  "'transfer management' endpoint" should "authorise and process UUID transfer IDs" in {
    val service = mock[TransferManagement]
    val auth = mock[Authorisation]
    when(auth.endpointAuthorisation(any[AuthorisationInput])).thenReturn(IO.unit)
    when(service.result(any[TransferManagementInput])).thenReturn(IO.pure(Right(())))
    val routes = new TransferManagementController(service, auth).routes.orNotFound
    val response = routes(managementRequest(s"""["$transferId"]""")).unsafeRunSync()
    response.status shouldBe Status.Ok
    checkValidResponseHeaders(response.headers, expectedHeaderCount = 5)
    val authInput = org.mockito.ArgumentCaptor.forClass(classOf[AuthorisationInput])
    verify(auth).endpointAuthorisation(authInput.capture())
    authInput.getValue.transferIds shouldBe Set(UUID.fromString(transferId))
    authInput.getValue.transferFunction shouldBe Management
    val serviceInput = org.mockito.ArgumentCaptor.forClass(classOf[TransferManagementInput])
    verify(service).result(serviceInput.capture())
    serviceInput.getValue.transferIds shouldBe List(UUID.fromString(transferId))
  }

  it should "reject reference strings" in {
    val service = mock[TransferManagement]
    val auth = mock[Authorisation]
    val routes = new TransferManagementController(service, auth).routes.orNotFound
    routes(managementRequest("""["TDR-2025-ABCD"]""")).unsafeRunSync().status shouldBe Status.BadRequest
    verify(service, never).result(any[TransferManagementInput])
  }

  it should "prevent processing when authorisation fails" in {
    val service = mock[TransferManagement]
    val auth = mock[Authorisation]
    when(auth.endpointAuthorisation(any[AuthorisationInput])).thenReturn(IO.raiseError(AuthorisationError("Access denied")))
    val routes = new TransferManagementController(service, auth).routes.orNotFound
    routes(managementRequest(s"""["$transferId"]""")).unsafeRunSync().status shouldBe Status.Forbidden
    verify(service, never).result(any[TransferManagementInput])
  }

  it should "return forbidden when the consignment has not been successfully exported" in {
    val service = mock[TransferManagement]
    val auth = mock[Authorisation]
    val message = s"Consignment $transferId has not been successfully exported"
    when(auth.endpointAuthorisation(any[AuthorisationInput])).thenReturn(IO.unit)
    when(service.result(any[TransferManagementInput])).thenReturn(IO.raiseError(TransferStateError(message)))
    val routes = new TransferManagementController(service, auth).routes.orNotFound
    val response = routes(managementRequest(s"""["$transferId"]""")).unsafeRunSync()
    response.status shouldBe Status.Forbidden
    response.as[Json].unsafeRunSync() shouldBe Json.obj("message" := message)
  }

  it should "process an adviser request when the consignment API grants access" in {
    graphqlOkJson(UUID.fromString(transferId))
    val service = mock[TransferManagement]
    when(service.result(any[TransferManagementInput])).thenReturn(IO.pure(Right(())))
    val routes = new TransferManagementController(service, Authorisation()).routes.orNotFound

    routes(managementRequest(s"""["$transferId"]""")).unsafeRunSync().status shouldBe Status.Ok
    val serviceInput = org.mockito.ArgumentCaptor.forClass(classOf[TransferManagementInput])
    verify(service).result(serviceInput.capture())
    serviceInput.getValue.transferIds shouldBe List(UUID.fromString(transferId))
  }

  it should "prevent processing when the consignment API denies access" in {
    wiremockGraphqlServer.stubFor(post(urlEqualTo(graphQlPath)).willReturn(aResponse().withStatus(403)))
    val service = mock[TransferManagement]
    val routes = new TransferManagementController(service, Authorisation()).routes.orNotFound

    val response = routes(managementRequest(s"""["$transferId"]""")).unsafeRunSync()
    response.status shouldBe Status.Forbidden
    response.as[Json].unsafeRunSync() shouldBe Json.obj("message" := s"User $userId does not have access to consignment: $transferId")
    verify(service, never).result(any[TransferManagementInput])
  }

  it should "reject non-advisers before authorisation or processing" in {
    val service = mock[TransferManagement]
    val auth = mock[Authorisation]
    val routes = new TransferManagementController(service, auth).routes.orNotFound

    for (bearer <- List(validUserToken().toString, validClientToken().toString)) {
      routes(managementRequest(s"""["$transferId"]""", bearer)).unsafeRunSync().status shouldBe Status.Forbidden
    }
    verify(auth, never).endpointAuthorisation(any[AuthorisationInput])
    verify(service, never).result(any[TransferManagementInput])
  }

  it should "reject invalid tokens before authorisation or processing" in {
    val service = mock[TransferManagement]
    val auth = mock[Authorisation]
    val routes = new TransferManagementController(service, auth).routes.orNotFound

    val response = routes(managementRequest(s"""["$transferId"]""", invalidToken.toString)).unsafeRunSync()
    response.status shouldBe Status.Unauthorized
    response.as[Json].unsafeRunSync() shouldBe invalidTokenExpectedResponse
    verify(auth, never).endpointAuthorisation(any[AuthorisationInput])
    verify(service, never).result(any[TransferManagementInput])
  }

  "'healthcheck' endpoint" should "return 200 if server running" in {
    val getHealthCheck = Request[IO](Method.GET, uri"/healthcheck")
    val response = TransferServiceServer.healthCheckRoute.orNotFound(getHealthCheck).unsafeRunSync()

    response.status shouldBe Status.Ok
    response.as[String].unsafeRunSync() shouldEqual "Healthy"
  }

  "server" should "serve HTTPS with the configured certificate" in {
    tlsFiles
      .flatMap(tls =>
        TransferServiceServer
          .serverResource(TransferServiceServer.healthCheckRoute.orNotFound, Port.fromInt(0).get, new TransportLayerSecurity(tls))
          .map(tls -> _)
      )
      .use { case (tls, server) =>
        IO.blocking {
          val trustStore = KeyStore.getInstance("PKCS12")
          trustStore.load(null, null)
          val keyStore = KeyStore.getInstance("PKCS12")
          val input = Files.newInputStream(Path.of(tls.keyStorePath))
          try keyStore.load(input, Array.emptyCharArray)
          finally input.close()
          trustStore.setCertificateEntry("server", keyStore.getCertificate("transfer-service"))
          val trustManagerFactory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm)
          trustManagerFactory.init(trustStore)
          val context = SSLContext.getInstance("TLS")
          context.init(null, trustManagerFactory.getTrustManagers, null)
          val https = URI.create(s"https://localhost:${server.address.getPort}/healthcheck").toURL.openConnection().asInstanceOf[HttpsURLConnection]
          https.setSSLSocketFactory(context.getSocketFactory)
          https.setConnectTimeout(3000)
          https.setReadTimeout(3000)
          try {
            https.getResponseCode shouldBe 200
            val body = https.getInputStream
            try new String(body.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8) shouldBe "Healthy"
            finally body.close()
          } finally https.disconnect()
        }
      }
      .timeout(15.seconds)
      .unsafeRunSync()
  }

  it should "reject plaintext HTTP" in {
    tlsFiles
      .flatMap(tls =>
        TransferServiceServer
          .serverResource(TransferServiceServer.healthCheckRoute.orNotFound, Port.fromInt(0).get, new TransportLayerSecurity(tls))
      )
      .use { server =>
        IO.blocking {
          val http = URI.create(s"http://localhost:${server.address.getPort}/healthcheck").toURL.openConnection()
          http.setConnectTimeout(3000)
          http.setReadTimeout(3000)
          intercept[IOException](http.getInputStream)
        }
      }
      .timeout(15.seconds)
      .unsafeRunSync()
  }

  it should "fail startup when the key store is missing" in {
    tlsFiles
      .use { tls =>
        TransferServiceServer
          .serverResource(
            TransferServiceServer.healthCheckRoute.orNotFound,
            Port.fromInt(0).get,
            new TransportLayerSecurity(tls.copy(keyStorePath = tls.keyStorePath + ".missing"))
          )
          .use(_ => IO.unit)
          .attempt
          .map(result => result.left.toOption.get shouldBe a[java.nio.file.NoSuchFileException])
      }
      .unsafeRunSync()
  }

  it should "fail startup when the key store is invalid" in {
    tlsFiles
      .use { tls =>
        IO.blocking(Files.writeString(Path.of(tls.keyStorePath), "invalid key store")) *>
          TransferServiceServer
            .serverResource(TransferServiceServer.healthCheckRoute.orNotFound, Port.fromInt(0).get, new TransportLayerSecurity(tls))
            .use(_ => IO.unit)
            .attempt
            .map(result => result.left.toOption.get shouldBe an[IOException])
      }
      .unsafeRunSync()
  }

  it should "fail startup when the key store contains no private key" in {
    tlsFiles
      .use { tls =>
        IO.blocking {
          val keyStore = KeyStore.getInstance("PKCS12")
          keyStore.load(null, Array.emptyCharArray)
          val output = Files.newOutputStream(Path.of(tls.keyStorePath))
          try keyStore.store(output, Array.emptyCharArray)
          finally output.close()
        } *> TransferServiceServer
          .serverResource(TransferServiceServer.healthCheckRoute.orNotFound, Port.fromInt(0).get, new TransportLayerSecurity(tls))
          .use(_ => IO.unit)
          .attempt
          .map(result => result.left.toOption.get shouldBe an[IllegalArgumentException])
      }
      .unsafeRunSync()
  }

  "'docs' endpoint" should "return 404 if the feature is blocked" in {
    val getDocs = Request[IO](Method.GET, uri"/docs/")
    val response = TransferServiceServer.allRoutes.orNotFound(getDocs).unsafeRunSync()
    response.status shouldBe Status.NotFound
  }

  "feature access blocks" should "control access to routes" in {
    for {
      blockIngestComplete <- List(false, true)
      blockApiDocumentation <- List(false, true)
      blockServiceEndpoints <- List(false, true)
    } {
      val blocks = ApplicationConfig.appConfig.featureAccessBlocks.copy(
        blockIngestComplete = blockIngestComplete,
        blockApiDocumentation = blockApiDocumentation,
        blockServiceEndpoints = blockServiceEndpoints
      )
      val app = TransferServiceServer.routesFor(blocks).orNotFound
      val management = app(Request[IO](Method.POST, uri"/admin/transfer/management/ingest-complete")).unsafeRunSync()
      val otherEndpoint = app(Request[IO](Method.GET, uri"/load/sharepoint/configuration")).unsafeRunSync()
      val health = app(Request[IO](Method.GET, uri"/healthcheck")).unsafeRunSync()
      val docs = app(Request[IO](Method.GET, uri"/docs/docs.yaml")).unsafeRunSync()

      management.status shouldBe (if (blockServiceEndpoints || blockIngestComplete) Status.NotFound else Status.Unauthorized)
      otherEndpoint.status shouldBe (if (blockServiceEndpoints) Status.NotFound else Status.Unauthorized)
      health.status shouldBe Status.Ok
      if (blockServiceEndpoints || blockApiDocumentation) docs.status shouldBe Status.NotFound
      else {
        docs.status shouldBe Status.Ok
        val yaml = docs.as[String].unsafeRunSync()
        yaml should include("/admin/transfer/management/ingest-complete")
        yaml should include("/load/")
      }
    }
  }

  def generateUri(uriString: String): Uri = {
    Uri.fromString(uriString).fold(e => throw new RuntimeException(e.message), uri => uri)
  }

  val sources: TableFor2[String, Int] = Table(
    ("Source", "Number of metadata property details"),
    (SourceSystemEnum.SharePoint.toString.toLowerCase, 11)
  )

  private def checkValidResponseHeaders(headers: Headers, expectedHeaderCount: Int = 7) = {
    headers.headers.size shouldBe expectedHeaderCount
    headers.get(CIString("X-Content-Type-Options")).get.head.value shouldBe "nosniff"
    headers.get(CIString("Strict-Transport-Security")).get.head.value shouldBe "max-age=31536000; includeSubDomains"
    headers.get(CIString("X-Frame-Options")).get.head.value shouldBe "DENY"
    headers.get(CIString("Referrer-Policy")).get.head.value shouldBe "origin"
    headers.get(CIString("Content-Security-Policy")).get.head.value shouldBe
      "child-src 'self'; default-src 'self'; base-uri 'none'; script-src 'strict-dynamic'; connect-src 'self'; object-src 'none'"
  }

  forAll(sources) { (source, numberPropertyDetails) =>
    val uri = generateUri(s"/load/$source/configuration")

    s"'load/$source/configuration' endpoint" should
      "return 200 with correct authorisation header" in {
        graphqlOkJson(UUID.fromString(transferId))
        val validToken = validUserToken()
        val bearer = CIString("Authorization")
        val authHeader = Header.Raw.apply(bearer, s"$validToken")
        val fakeHeaders = Headers.apply(authHeader)
        val response = LoadController
          .apply()
          .configurationRoute
          .orNotFound
          .run(
            Request(method = Method.GET, uri = uri, headers = fakeHeaders)
          )
          .unsafeRunSync()

        response.status shouldBe Status.Ok
        checkValidResponseHeaders(response.headers)
        val body = response.as[Json].unsafeRunSync()
        val transferConfiguration = body.as[TransferConfiguration].toOption.get
        transferConfiguration.maxNumberRecords shouldBe 3000
        transferConfiguration.customMetadataConfiguration.required shouldBe false
        transferConfiguration.metadataPropertyDetails.size shouldBe numberPropertyDetails
        transferConfiguration.disallowedFileExtensions.size shouldBe 0
        transferConfiguration.disallowedFileNames.size shouldBe ExcludedFilenames.all.size
        transferConfiguration.display.size shouldBe 0
      }

    s"'load/$source/configuration' endpoint" should "return 401 response with incorrect authorisation header" in {
      val token = invalidToken
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$token")
      val fakeHeaders = Headers.apply(authHeader)
      val response = LoadController
        .apply()
        .configurationRoute
        .orNotFound
        .run(
          Request(method = Method.GET, uri = uri, headers = fakeHeaders)
        )
        .unsafeRunSync()

      response.status shouldBe Status.Unauthorized
      response.as[Json].unsafeRunSync() shouldEqual invalidTokenExpectedResponse
    }
  }

  forAll(sources) { (source, _) =>
    val uri = generateUri(s"/load/$source/initiate")
    val expectedRecordsDestination = AWSS3LoadDestination("aws-region", "s3BucketNameRecordsArn", "s3BucketNameRecordsName", s"$userId/$source/$transferId/records")
    val expectedMetadataLoadDestination = AWSS3LoadDestination("aws-region", "s3BucketNameMetadataArn", "s3BucketNameMetadataName", s"$userId/$source/$transferId/metadata")

    s"'load/$source/initiate' endpoint" should "return 200 with correct authorisation header" in {
      graphqlOkJson(UUID.fromString(transferId))
      val validToken = validUserToken()
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$validToken")
      val fakeHeaders = Headers.apply(authHeader)
      val response = LoadController
        .apply()
        .initiateLoadRoute
        .orNotFound
        .run(
          Request(method = Method.POST, uri = uri, headers = fakeHeaders)
        )
        .unsafeRunSync()

      response.status shouldBe Status.Ok
      checkValidResponseHeaders(response.headers)
      val body = response.as[Json].unsafeRunSync()
      val loadDetails = body.as[LoadDetails].toOption.get
      loadDetails.transferId.toString shouldBe transferId
      loadDetails.transferReference shouldBe transferRef
      loadDetails.metadataLoadDestination shouldEqual expectedMetadataLoadDestination
      loadDetails.recordsLoadDestination shouldEqual expectedRecordsDestination
    }

    s"'load/$source/initiate' endpoint with optional transfer id argument" should "return 200 with correct authorisation header" in {
      val uriOptionalTransferId = generateUri(s"/load/$source/initiate/?transferId=$transferId")
      graphqlOkJson(UUID.fromString(transferId))
      val validToken = validUserToken()
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$validToken")
      val fakeHeaders = Headers.apply(authHeader)
      val response = LoadController
        .apply()
        .initiateLoadRoute
        .orNotFound
        .run(
          Request(method = Method.POST, uri = uriOptionalTransferId, headers = fakeHeaders)
        )
        .unsafeRunSync()

      response.status shouldBe Status.Ok
      checkValidResponseHeaders(response.headers)
      val body = response.as[Json].unsafeRunSync()
      val loadDetails = body.as[LoadDetails].toOption.get
      loadDetails.transferId.toString shouldBe transferId
      loadDetails.transferReference shouldBe transferRef
      loadDetails.metadataLoadDestination shouldEqual expectedMetadataLoadDestination
      loadDetails.recordsLoadDestination shouldEqual expectedRecordsDestination
    }

    s"'load/$source/initiate' endpoint with optional transfer id argument" should "return 403 response when transfer not in correct upload state" in {
      val uriOptionalTransferId = generateUri(s"/load/$source/initiate/?transferId=$transferId")
      graphqlOkJson(UUID.fromString(transferId), overrideStatusType = SeriesType, uploadStatusValue = CompletedValue.value, addUploadStatus = true)
      val validToken = validUserToken()
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$validToken")
      val fakeHeaders = Headers.apply(authHeader)
      val response = LoadController
        .apply()
        .initiateLoadRoute
        .orNotFound
        .run(
          Request(method = Method.POST, uri = uriOptionalTransferId, headers = fakeHeaders)
        )
        .unsafeRunSync()

      response.status shouldBe Status.Forbidden
      val error = response.as[String].unsafeRunSync()
      error.contains(s"Existing consignment state incorrect for upload: $transferId")
    }

    s"'load/$source/initiate' endpoint with optional transfer id argument" should "return 500 response when transfer does not exist" in {
      val uriOptionalTransferId = generateUri(s"/load/$source/initiate/?transferId=${UUID.randomUUID()}")
      graphqlOkJson(UUID.fromString(transferId), consignmentExists = false)
      val validToken = validUserToken()
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$validToken")
      val fakeHeaders = Headers.apply(authHeader)
      val response = LoadController
        .apply()
        .initiateLoadRoute
        .orNotFound
        .run(
          Request(method = Method.POST, uri = uriOptionalTransferId, headers = fakeHeaders)
        )
        .unsafeRunSync()

      response.status shouldBe Status.InternalServerError
    }

    s"'load/$source/initiate' endpoint with optional transfer id argument" should "return 401 response when user does not have access to the transfer" in {
      val uriOptionalTransferId = generateUri(s"/load/$source/initiate/?transferId=$transferId")
      graphqlOkJson(UUID.fromString(transferId))
      val mockAuthorisation = mock[Authorisation]
      val validToken = validUserToken()
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$validToken")
      val fakeHeaders = Headers.apply(authHeader)

      when(mockAuthorisation.endpointAuthorisation(any[AuthorisationInput]))
        .thenReturn(IO.raiseError(AuthenticationError("Authentication error message")))

      val response = new LoadController(DataLoadConfiguration(), DataLoadInitiation(), DataLoadProcessor(), mockAuthorisation).initiateLoadRoute.orNotFound
        .run(
          Request(method = Method.POST, uri = uriOptionalTransferId, headers = fakeHeaders)
        )
        .unsafeRunSync()

      val expectedErrorJson = Json.obj(
        "message" := "Authentication error message"
      )
      response.status shouldBe Status.Unauthorized
      response.as[Json].unsafeRunSync() shouldEqual expectedErrorJson
    }

    s"'load/$source/initiate' endpoint" should "return 401 response with incorrect authorisation header" in {
      val token = invalidToken
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$token")
      val fakeHeaders = Headers.apply(authHeader)
      val response = LoadController
        .apply()
        .initiateLoadRoute
        .orNotFound
        .run(
          Request(method = Method.POST, uri = uri, headers = fakeHeaders)
        )
        .unsafeRunSync()

      response.status shouldBe Status.Unauthorized
      response.as[Json].unsafeRunSync() shouldEqual invalidTokenExpectedResponse
    }

    s"'load/$source/initiate' endpoint" should "return 403 response when a user has too many transfers without a series assigned" in {
      graphqlOkJson(UUID.fromString(transferId), overrideStatusType = UploadType)
      val validToken = validUserToken()
      val bearer = CIString("Authorization")
      val authHeader = Header.Raw.apply(bearer, s"$validToken")
      val fakeHeaders = Headers.apply(authHeader)
      val response = LoadController
        .apply()
        .initiateLoadRoute
        .orNotFound
        .run(
          Request(method = Method.POST, uri = uri, headers = fakeHeaders)
        )
        .unsafeRunSync()

      response.status shouldBe Status.Forbidden
      val error = response.as[String].unsafeRunSync()
      error.contains(s"User $userId has too many consignments without series assigned")
    }
  }

  forAll(sources) { (source, _) =>
    {
      val uri = generateUri(s"/load/$source/complete/6e3b76c4-1745-4467-8ac5-b4dd736e1b3e")

      s"'load/$source/complete' endpoint" should "return 200 with correct authorisation header" in {
        graphqlOkJson(UUID.fromString(transferId))
        val sqs = mock[SQSUtils]
        when(sqs.send(any[String], any[String], any[Option[String]]))
          .thenReturn(SendMessageResponse.builder().messageId("test-message-id").build())

        val config = ApplicationConfig.appConfig
        val messages = new Messages(sqs, config.sqs)
        val processor = new DataLoadProcessor(messages, config, GraphQlApiService.service)
        val controller = new LoadController(
          DataLoadConfiguration(),
          DataLoadInitiation(),
          processor,
          Authorisation()
        )

        val loadCompletionBody = LoadCompletion(3, 3, Set()).asJson
        val validToken = validUserToken()
        val bearer = CIString("Authorization")
        val authHeader = Header.Raw.apply(bearer, s"$validToken")
        val fakeHeaders = Headers.apply(authHeader)
        val response = controller.completeLoadRoute.orNotFound
          .run(
            Request(method = Method.POST, uri = uri, headers = fakeHeaders).withEntity(loadCompletionBody)
          )
          .unsafeRunSync()

        response.status shouldBe Status.Ok
        checkValidResponseHeaders(response.headers)
        response.as[String].unsafeRunSync() shouldEqual "{\"transferId\":\"6e3b76c4-1745-4467-8ac5-b4dd736e1b3e\",\"success\":true}"
      }

      s"'load/$source/complete' endpoint" should "return 401 response with incorrect authorisation header" in {
        val token = invalidToken
        val bearer = CIString("Authorization")
        val authHeader = Header.Raw.apply(bearer, s"$token")
        val fakeHeaders = Headers.apply(authHeader)
        val response = LoadController
          .apply()
          .completeLoadRoute
          .orNotFound
          .run(
            Request(method = Method.POST, uri = uri, headers = fakeHeaders)
          )
          .unsafeRunSync()

        response.status shouldBe Status.Unauthorized
        response.as[Json].unsafeRunSync() shouldEqual invalidTokenExpectedResponse
      }
    }
  }

  s"'errors/load/' endpoint" should "return 200 with correct authorisation header" in {
    graphqlOkJson(UUID.fromString(transferId), uploadStatusValue = CompletedValue.value)
    val validToken = validUserToken()
    val bearer = CIString("Authorization")
    val authHeader = Header.Raw.apply(bearer, s"$validToken")
    val fakeHeaders = Headers.apply(authHeader)

    val jsonResponse = Json.obj(
      "consignmentId" := s"$transferId",
      "errorCode" := "AGGREGATE_PROCESSING.CLIENT_DATA_LOAD.FAILURE",
      "errorMessage" := s"Client data load errors for consignment: $transferId"
    )

    val mockedTransferErrors = mock[TransferErrors]
    when(mockedTransferErrors.result(any[TransferErrorsInput]()))
      .thenReturn(
        IO.pure(
          Right(
            TransferErrorsResults(
              uploadCompleted = true,
              errors = List(jsonResponse),
              transferId = UUID.fromString(transferId)
            )
          )
        )
      )

    val controller = new TransferErrorsController(mockedTransferErrors, Authorisation())

    val response = controller.getErrorsRoute.orNotFound
      .run(
        Request(method = Method.GET, uri = generateUri(s"/errors/load/$transferId"), headers = fakeHeaders)
      )
      .unsafeRunSync()

    response.status shouldBe Status.Ok
    checkValidResponseHeaders(response.headers)
    val body = response.as[Json].unsafeRunSync()
    val expectedJson = Json.obj(
      "uploadCompleted" -> Json.fromBoolean(true),
      "errors" -> Json.arr(jsonResponse),
      "transferId" -> Json.fromString(transferId)
    )
    body shouldEqual expectedJson
  }

  s"'errors/load/' endpoint" should "return 500 response when a user is authenticated but an exception is thrown" in {
    graphqlOkJson(UUID.fromString(transferId), uploadStatusValue = CompletedValue.value)
    val validToken = validUserToken()
    val bearer = CIString("Authorization")
    val authHeader = Header.Raw.apply(bearer, s"$validToken")
    val fakeHeaders = Headers.apply(authHeader)

    val response = TransferErrorsController
      .apply()
      .getErrorsRoute
      .orNotFound
      .run(
        Request(method = Method.GET, uri = generateUri(s"/errors/load/$transferId"), headers = fakeHeaders)
      )
      .unsafeRunSync()

    response.status shouldBe Status.InternalServerError
  }

  s"'errors/load/' endpoint" should "return 401 response with incorrect authorisation header" in {
    val token = invalidToken
    val bearer = CIString("Authorization")
    val authHeader = Header.Raw.apply(bearer, s"$token")
    val fakeHeaders = Headers.apply(authHeader)

    val response = TransferErrorsController
      .apply()
      .getErrorsRoute
      .orNotFound
      .run(
        Request(method = Method.GET, uri = generateUri(s"/errors/load/$transferId"), headers = fakeHeaders)
      )
      .unsafeRunSync()

    response.status shouldBe Status.Unauthorized
    response.as[Json].unsafeRunSync() shouldEqual invalidTokenExpectedResponse
  }

  "unknown source system in endpoint" should "return 400 response with correct authorisation header" in {
    val validToken = validUserToken()
    val bearer = CIString("Authorization")
    val authHeader = Header.Raw.apply(bearer, s"$validToken")
    val fakeHeaders = Headers.apply(authHeader)
    val response = LoadController
      .apply()
      .initiateLoadRoute
      .orNotFound
      .run(
        Request(method = Method.POST, uri = uri"/load/unknown/initiate", headers = fakeHeaders)
      )
      .unsafeRunSync()

    response.status shouldBe Status.BadRequest
  }

  "unknown source system in endpoint" should "return 400 response with incorrect authorisation header" in {
    val token = invalidToken
    val bearer = CIString("Authorization")
    val authHeader = Header.Raw.apply(bearer, s"$token")
    val fakeHeaders = Headers.apply(authHeader)
    val response = LoadController
      .apply()
      .initiateLoadRoute
      .orNotFound
      .run(
        Request(method = Method.POST, uri = uri"/load/unknown/initiate", headers = fakeHeaders)
      )
      .unsafeRunSync()

    response.status shouldBe Status.BadRequest
  }
}
