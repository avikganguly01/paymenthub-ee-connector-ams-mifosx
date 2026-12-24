package org.mifos.connector.fineractstub;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.mifos.connector.common.interceptor.service.JsonWebSignatureService;
import org.mifos.connector.fineractstub.api.TransactionsApiController;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

/** The Fineract stub takes a loan repayment that leaves fields out, as real Fineract does with paymentTypeId. */
@WebMvcTest(TransactionsApiController.class)
class LoanRepaymentStubTest {

    @Autowired
    private MockMvc mockMvc;

    // the slice picks up the signature interceptor from paymenthub-ee-core, which needs this bean
    @MockitoBean
    private JsonWebSignatureService jsonWebSignatureService;

    @Test
    void aLoanRepaymentWithoutEveryFieldIsAccepted() throws Exception {
        mockMvc.perform(post("/fineract/transactions/loanrepayment").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().is2xxSuccessful());
    }
}
