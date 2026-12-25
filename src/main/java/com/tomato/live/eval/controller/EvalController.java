package com.tomato.live.eval.controller;

import com.tomato.live.eval.dto.CreateEvalActorsRequest;
import com.tomato.live.eval.dto.CreateEvalActorsResponse;
import com.tomato.live.eval.service.EvalActorProvisioningService;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnExpression("${tomato.api.enabled:true} and ${eval.api.enabled:false}")
public class EvalController {

    private final EvalActorProvisioningService provisioningService;

    public EvalController(EvalActorProvisioningService provisioningService) {
        this.provisioningService = provisioningService;
    }

    @PostMapping("/actors")
    public ResponseEntity<CreateEvalActorsResponse> createActors(
            @Valid @RequestBody CreateEvalActorsRequest request
    ) {
        CreateEvalActorsResponse response = provisioningService.provision(request);
        return ResponseEntity.status(HttpStatus.CREATED).body(response);
    }
}
