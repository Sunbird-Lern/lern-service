package controllers.viewer;

import com.fasterxml.jackson.databind.JsonNode;
import controllers.BaseController;
import org.apache.pekko.actor.ActorRef;
import org.sunbird.auth.verifier.AccessTokenValidator;
import org.sunbird.exception.ProjectCommonException;
import org.sunbird.keys.JsonKey;
import org.sunbird.request.Request;
import org.sunbird.response.ResponseCode;
import org.sunbird.viewer.competency.CompetencyRequests;
import play.mvc.Http;
import play.mvc.Result;

import javax.inject.Inject;
import javax.inject.Named;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.function.UnaryOperator;

// competency APIs -> competency-actor; learner operations take the user from the token, /private ones name the target user in the body
public class CompetencyController extends BaseController {

    private final ActorRef competencyActor;

    @Inject
    public CompetencyController(@Named("competency-actor") ActorRef competencyActor) {
        this.competencyActor = competencyActor;
    }

    public CompletionStage<Result> profileRead(Http.Request httpRequest) {
        return dispatch("profileRead", httpRequest, CompetencyRequests::forSelf);
    }

    public CompletionStage<Result> gapRead(Http.Request httpRequest) {
        return dispatch("gapRead", httpRequest, CompetencyRequests::forSelf);
    }

    public CompletionStage<Result> recommend(Http.Request httpRequest) {
        return dispatch("recommend", httpRequest, CompetencyRequests::forSelf);
    }

    public CompletionStage<Result> roleUpdate(Http.Request httpRequest) {
        return dispatch("roleUpdate", httpRequest, CompetencyRequests::forLearnerRoleUpdate);
    }

    public CompletionStage<Result> coverageRead(Http.Request httpRequest) {
        return dispatch("coverageRead", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> roleHistoryRead(Http.Request httpRequest) {
        return dispatch("roleHistoryRead", httpRequest, CompetencyRequests::forSelf);
    }

    public CompletionStage<Result> roleDefRead(Http.Request httpRequest) {
        return adminOnly("roleDefRead", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> roleUpsert(Http.Request httpRequest) {
        return adminOnly("roleUpsert", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> roleRetire(Http.Request httpRequest) {
        return adminOnly("roleRetire", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> roleImport(Http.Request httpRequest) {
        return adminOnly("roleImport", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> roleAssign(Http.Request httpRequest) {
        return adminOnly("roleAssign", httpRequest, CompetencyRequests::stampCaller);
    }

    public CompletionStage<Result> roleList(String frameworkId, Http.Request httpRequest) {
        return dispatch("roleList", httpRequest, r -> CompetencyRequests.forRoleList(r, frameworkId));
    }

    public CompletionStage<Result> userRoleHistoryRead(Http.Request httpRequest) {
        return adminOnly("userRoleHistoryRead", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> privateRoleUpdate(Http.Request httpRequest) {
        return dispatch("roleUpdate", httpRequest, CompetencyRequests::forHrmsRoleUpdate);
    }

    public CompletionStage<Result> evidenceImport(Http.Request httpRequest) {
        return dispatch("evidenceImport", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> evidenceRevoke(Http.Request httpRequest) {
        return dispatch("evidenceRevoke", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> reproject(Http.Request httpRequest) {
        return dispatch("reproject", httpRequest, UnaryOperator.identity());
    }

    public CompletionStage<Result> cacheInvalidate(Http.Request httpRequest) {
        return dispatch("cacheInvalidate", httpRequest, UnaryOperator.identity());
    }

    // Kong sees one shared consumer for every logged-in user, so the admin check has to read the user token
    private CompletionStage<Result> adminOnly(String operation, Http.Request httpRequest, UnaryOperator<Request> prepare) {
        if (!isCompetencyAdmin(httpRequest)) {
            return CompletableFuture.completedFuture(createCommonExceptionResponse(
                new ProjectCommonException(ResponseCode.unAuthorized,
                    "Competency role authoring requires an organisation administrator.",
                    ResponseCode.UNAUTHORIZED.getResponseCode()),
                httpRequest));
        }
        return dispatch(operation, httpRequest, prepare);
    }

    private boolean isCompetencyAdmin(Http.Request httpRequest) {
        try {
            String token = httpRequest.header(JsonKey.X_AUTHENTICATED_USER_TOKEN).orElse(null);
            return token != null && CompetencyRequests.isAdmin(AccessTokenValidator.validateToken(token));
        } catch (Exception e) {
            return false;
        }
    }

    private CompletionStage<Result> dispatch(String operation, Http.Request httpRequest, UnaryOperator<Request> prepare) {
        try {
            JsonNode body = httpRequest.body().asJson();
            Request request = body != null
                ? createAndInitRequest(operation, body, httpRequest)
                : createAndInitRequest(operation, httpRequest);
            return actorResponseHandler(competencyActor, prepare.apply(request), timeout, null, httpRequest);
        } catch (Exception e) {
            return CompletableFuture.completedFuture(createCommonExceptionResponse(e, httpRequest));
        }
    }
}
