package uk.gov.nationalarchives.tdr.transfer.service.services

import cats.effect.IO
import cats.implicits.{catsSyntaxMonadIdOps, catsSyntaxOptionId}
import graphql.codegen.AddConsignment.{addConsignment => ac}
import graphql.codegen.AddOrUpdateConsignmenetMetadata.{addOrUpdateConsignmentMetadata => acm}
import graphql.codegen.GetConsignment.getConsignment.GetConsignment
import graphql.codegen.GetConsignment.{getConsignment => gc}
import graphql.codegen.GetConsignmentExport.{getConsignmentForExport => exportQuery}
import graphql.codegen.GetConsignmentStatus.getConsignmentStatus.GetConsignment.ConsignmentStatuses
import graphql.codegen.GetConsignmentStatus.{getConsignmentStatus => getStatus}
import graphql.codegen.GetConsignmentSummary.{getConsignmentSummary => getSummary}
import graphql.codegen.GetConsignments.getConsignments.Consignments
import graphql.codegen.GetConsignments.getConsignments.Consignments.Edges.Node
import graphql.codegen.GetConsignments.{getConsignments => gcs}
import graphql.codegen.StartUpload.{startUpload => su}
import graphql.codegen.UpdateConsignmentStatus.{updateConsignmentStatus => ucs}
import graphql.codegen.types._
import graphql.codegen.{AddConsignment, GetConsignmentSummary}
import org.typelevel.log4cats.SelfAwareStructuredLogger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import sttp.client3.{HttpURLConnectionBackend, Identity, SttpBackend}
import uk.gov.nationalarchives.tdr.GraphQLClient
import uk.gov.nationalarchives.tdr.common.utils.statecontrol.{CurrentState, TransferState}
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusTypes.StatusType
import uk.gov.nationalarchives.tdr.common.utils.statuses.StatusValues.StatusValue
import uk.gov.nationalarchives.tdr.keycloak.Token
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig
import uk.gov.nationalarchives.tdr.transfer.service.ApplicationConfig.appConfig
import uk.gov.nationalarchives.tdr.transfer.service.api.errors.TransferStateError
import uk.gov.nationalarchives.tdr.transfer.service.api.model.SourceSystem.SourceSystemEnum.SourceSystem
import uk.gov.nationalarchives.tdr.transfer.service.services.GraphQlApiService.{consignmentsPaginationLimit, errorMessagePatterns}

import java.util.UUID
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

class GraphQlApiService(
    addConsignmentClient: GraphQLClient[ac.Data, ac.Variables],
    consignmentMetadataClient: GraphQLClient[acm.Data, acm.Variables],
    startUploadClient: GraphQLClient[su.Data, su.Variables],
    existingConsignmentClient: GraphQLClient[getSummary.Data, getSummary.Variables],
    consignmentStateClient: GraphQLClient[getStatus.Data, getStatus.Variables],
    getConsignmentClient: GraphQLClient[gc.Data, gc.Variables],
    updateConsignmentStatusClient: GraphQLClient[ucs.Data, ucs.Variables],
    getConsignmentsClient: GraphQLClient[gcs.Data, gcs.Variables],
    getConsignmentForExportClient: GraphQLClient[exportQuery.Data, exportQuery.Variables]
)(implicit
    backend: SttpBackend[Identity, Any],
    logger: SelfAwareStructuredLogger[IO]
) {
  private def blockingFutureToIO[T](future: => Future[T]): IO[T] =
    IO.blocking(future).flatMap(result => IO.fromFuture(IO.pure(result)))

  private case class UserConsignments(consignments: List[Consignments], nextPage: Boolean, currentCursor: Option[String]) {
    def nodes: List[Node] = consignments.flatMap(_.edges).flatMap(_.map(_.map(_.node))).flatten
  }

  def getConsignment(token: Token, consignmentId: UUID): IO[GetConsignment] = {
    for {
      consignmentResult <- blockingFutureToIO(getConsignmentClient.getResult(token.bearerAccessToken, gc.document, gc.Variables(consignmentId).some))
      consignmentData <- IO.fromOption(consignmentResult.data)(new RuntimeException(s"Failed to retrieve consignment information for consignment: $consignmentId"))
    } yield consignmentData.getConsignment.get
  }

  def getConsignmentExport(token: Token, transferId: UUID): IO[exportQuery.GetConsignment] = {
    for {
      response <- blockingFutureToIO(getConsignmentForExportClient.getResult(token.bearerAccessToken, exportQuery.document, Some(exportQuery.Variables(transferId))))
      data <- IO.fromOption(response.data)(new RuntimeException(s"Failed to retrieve consignment: $transferId"))
      consignment <- IO.fromOption(data.getConsignment)(new RuntimeException(s"Consignment not found: $transferId"))
    } yield consignment
  }

  def consignments(currentCursor: Option[String], consignmentFilters: ConsignmentFilters, token: Token): IO[Consignments] = {
    for {
      results <- blockingFutureToIO(
        getConsignmentsClient
          .getResult(token.bearerAccessToken, gcs.document, gcs.Variables(consignmentsPaginationLimit, currentCursor, None, Option(consignmentFilters), None).some)
      )
      data <- IO.fromOption(results.data)(new RuntimeException(s"Failed to retrieve consignments"))
    } yield data.consignments
  }

  def getAllUserConsignments(token: Token): IO[List[Node]] = {
    val filter = ConsignmentFilters(Some(token.userId), Some("standard"))
    UserConsignments(Nil, nextPage = true, None)
      .iterateUntilM(ucs => {
        consignments(ucs.currentCursor, filter, token)
          .map(c => UserConsignments(ucs.consignments :+ c, c.pageInfo.hasNextPage, c.pageInfo.endCursor))
      })(_.nextPage == false)
  }.map(_.nodes)

  def existingConsignment(token: Token, consignmentId: UUID): IO[GetConsignmentSummary.getConsignmentSummary.GetConsignment] = {
    for {
      summaryResult <- blockingFutureToIO(existingConsignmentClient.getResult(token.bearerAccessToken, getSummary.document, getSummary.Variables(consignmentId).some))
      summaryData <- IO.fromOption(summaryResult.data)(new RuntimeException(s"Failed to retrieve summary information for consignment: $consignmentId"))
    } yield summaryData.getConsignment.get
  }

  def consignmentState(token: Token, consignmentId: UUID): IO[List[ConsignmentStatuses]] = {
    for {
      consignmentState <- blockingFutureToIO(consignmentStateClient.getResult(token.bearerAccessToken, getStatus.document, getStatus.Variables(consignmentId).some))
      stateData <- IO.fromOption(consignmentState.data)(new RuntimeException(s"Failed to retrieve state for consignment: $consignmentId"))
    } yield stateData.getConsignment.get.consignmentStatuses
  }

  def addConsignment(token: Token, sourceSystem: SourceSystem): IO[AddConsignment.addConsignment.AddConsignment] = {
    for {
      addConsignmentResult <- blockingFutureToIO(addConsignmentClient.getResult(token.bearerAccessToken, ac.document, ac.Variables(AddConsignmentInput(None, "standard")).some))
      addConsignmentData <- IO.fromOption(addConsignmentResult.data)(new RuntimeException(s"Consignment not added for user ${token.userId}"))
      consignmentId = addConsignmentData.addConsignment.consignmentid.get
      consignmentMetadata = AddOrUpdateConsignmentMetadata("SourceSystem", sourceSystem.toString)
      consignmentMetadataResult <- blockingFutureToIO(
        consignmentMetadataClient.getResult(
          token.bearerAccessToken,
          acm.document,
          acm.Variables(AddOrUpdateConsignmentMetadataInput(consignmentId, List(consignmentMetadata))).some
        )
      )
      _ <- IO.fromOption(consignmentMetadataResult.data)(new RuntimeException(s"Consignment metadata not added for $consignmentId"))
    } yield addConsignmentData.addConsignment
  }

  def startUpload(token: Token, consignmentId: UUID, parentFolder: Option[String] = None, includeTopLevelFolder: Option[Boolean] = None): IO[String] = {
    for {
      result <- blockingFutureToIO(
        startUploadClient.getResult(token.bearerAccessToken, su.document, su.Variables(StartUploadInput(consignmentId, parentFolder.getOrElse(""), includeTopLevelFolder)).some)
      )
      data <- IO.fromOption(result.data)(new RuntimeException(s"Load not started for consignment: $consignmentId"))
    } yield data.startUpload
  }

  def updateState(
      token: Token,
      transferId: UUID,
      statusType: StatusType,
      statusValue: StatusValue
  ): IO[Option[Int]] =
    for {
      statuses <- consignmentState(token, transferId)
      result <- IO {
        TransferState(statusType)
          .checkStateChange(statusValue, CurrentState(transferId, statuses))
      }.flatMap(
        _.fold(
          err =>
            logger.error(s"${errorMessagePatterns.inCorrectUploadState}: ${err.message}") *>
              IO.raiseError(TransferStateError(s"Unable to update consignment state: $transferId")),
          _ => updateConsignmentStatus(token, transferId, statusType, statusValue)
        )
      )
    } yield result

  def updateConsignmentStatus(token: Token, consignmentId: UUID, statusType: StatusType, statusValue: StatusValue): IO[Option[Int]] = {
    for {
      result <- blockingFutureToIO(
        updateConsignmentStatusClient.getResult(
          token.bearerAccessToken,
          ucs.document,
          ucs.Variables(ConsignmentStatusInput(consignmentId, statusType.id, Some(statusValue.value), None, None)).some
        )
      )
      data <- IO.fromOption(result.data)(new RuntimeException(s"Unable to update status for consignment: $consignmentId"))
    } yield data.updateConsignmentStatus
  }
}

object GraphQlApiService {
  implicit val backend: SttpBackend[Identity, Any] = HttpURLConnectionBackend()
  implicit def logger: SelfAwareStructuredLogger[IO] = Slf4jLogger.getLogger[IO]
  private val apiConfig = appConfig.consignmentApi
  private val apiUrl = apiConfig.url
  private val consignmentsPaginationLimit = apiConfig.consignmentsPaginationLimit
  private val errorMessagePatterns: ApplicationConfig.ErrorMessagePatterns = appConfig.errorMessagePatterns

  val service: GraphQlApiService = GraphQlApiService.apply(
    new GraphQLClient[ac.Data, ac.Variables](apiUrl),
    new GraphQLClient[acm.Data, acm.Variables](apiUrl),
    new GraphQLClient[su.Data, su.Variables](apiUrl),
    new GraphQLClient[getSummary.Data, getSummary.Variables](apiUrl),
    new GraphQLClient[getStatus.Data, getStatus.Variables](apiUrl),
    new GraphQLClient[gc.Data, gc.Variables](apiUrl),
    new GraphQLClient[ucs.Data, ucs.Variables](apiUrl),
    new GraphQLClient[gcs.Data, gcs.Variables](apiUrl),
    new GraphQLClient[exportQuery.Data, exportQuery.Variables](apiUrl)
  )

  def apply(
      addConsignmentClient: GraphQLClient[ac.Data, ac.Variables],
      consignmentMetadataClient: GraphQLClient[acm.Data, acm.Variables],
      startUploadClient: GraphQLClient[su.Data, su.Variables],
      getConsignmentSummaryClient: GraphQLClient[getSummary.Data, getSummary.Variables],
      getConsignmentStatus: GraphQLClient[getStatus.Data, getStatus.Variables],
      getConsignment: GraphQLClient[gc.Data, gc.Variables],
      updateConsignmentStatusClient: GraphQLClient[ucs.Data, ucs.Variables],
      getConsignmentsClient: GraphQLClient[gcs.Data, gcs.Variables],
      getConsignmentForExportClient: GraphQLClient[exportQuery.Data, exportQuery.Variables]
  )(implicit backend: SttpBackend[Identity, Any], logger: SelfAwareStructuredLogger[IO]) =
    new GraphQlApiService(
      addConsignmentClient,
      consignmentMetadataClient,
      startUploadClient,
      getConsignmentSummaryClient,
      getConsignmentStatus,
      getConsignment,
      updateConsignmentStatusClient,
      getConsignmentsClient,
      getConsignmentForExportClient
    )
}
