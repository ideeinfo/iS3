package com.tongji.is3.poc.adapter.data;

import com.tongji.is3.poc.auth.SessionIdentity;
import com.tongji.is3.poc.generated.api.SpatialApi;
import com.tongji.is3.poc.generated.model.OnlineGisFetchRequest;
import com.tongji.is3.poc.generated.model.OnlineGisFetchResponse;
import com.tongji.is3.poc.generated.model.OnlineGisSearchRequest;
import com.tongji.is3.poc.generated.model.OnlineGisSearchResponse;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.RestController;

@RestController
public class OnlineGisController implements SpatialApi {
    private final HttpServletRequest request;
    private final OnlineGisService onlineGis;

    public OnlineGisController(HttpServletRequest request, OnlineGisService onlineGis) {
        this.request = request;
        this.onlineGis = onlineGis;
    }

    @Override
    public ResponseEntity<OnlineGisSearchResponse> searchOnlineGis(OnlineGisSearchRequest body) {
        return ResponseEntity.ok(onlineGis.search(SessionIdentity.require(request), body));
    }

    @Override
    public ResponseEntity<OnlineGisFetchResponse> fetchOnlineGis(OnlineGisFetchRequest body) {
        return ResponseEntity.status(HttpStatus.CREATED)
            .body(onlineGis.fetch(SessionIdentity.require(request), body));
    }
}
