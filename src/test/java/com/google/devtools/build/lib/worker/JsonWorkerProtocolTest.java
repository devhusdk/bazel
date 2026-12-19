// Copyright 2026 The Bazel Authors. All rights reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//    http://www.apache.org/licenses/LICENSE-2.0
//
// Unless required by applicable law or agreed to in writing, software
// distributed under the License is distributed on an "AS IS" BASIS,
// WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
// See the License for the specific language governing permissions and
// limitations under the License.

package com.google.devtools.build.lib.worker;

import static com.google.common.truth.Truth.assertThat;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.assertThrows;

import com.google.devtools.build.lib.worker.WorkerProtocol.WorkResponse;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.junit.runners.JUnit4;

/** Tests for {@link JsonWorkerProtocol}. */
@RunWith(JUnit4.class)
public final class JsonWorkerProtocolTest {

  private static JsonWorkerProtocol protocolReading(String workerOutput) {
    return new JsonWorkerProtocol(
        new ByteArrayOutputStream(), new ByteArrayInputStream(workerOutput.getBytes(UTF_8)));
  }

  @Test
  public void getResponse_outputClosedBeforeAnyResponse_returnsNull() throws IOException {
    JsonWorkerProtocol protocol = protocolReading("");

    assertThat(protocol.getResponse()).isNull();
  }

  @Test
  public void getResponse_outputClosedBetweenResponses_returnsNull() throws IOException {
    JsonWorkerProtocol protocol = protocolReading("{\"requestId\":1,\"exitCode\":2}\n\n  ");

    assertThat(protocol.getResponse())
        .isEqualTo(WorkResponse.newBuilder().setRequestId(1).setExitCode(2).build());
    assertThat(protocol.getResponse()).isNull();
  }

  @Test
  public void getResponse_outputClosedInsideFirstResponse_throws() {
    JsonWorkerProtocol protocol = protocolReading("{\"requestId\":1,\"exitCode\":");

    IOException e = assertThrows(IOException.class, protocol::getResponse);
    assertThat(e).hasMessageThat().contains("Could not parse json work request correctly");
  }

  @Test
  public void getResponse_outputClosedInsideLaterResponse_throws() throws IOException {
    JsonWorkerProtocol protocol = protocolReading("{\"requestId\":1}\n{\"requestId\":2,\"out");

    assertThat(protocol.getResponse()).isEqualTo(WorkResponse.newBuilder().setRequestId(1).build());
    IOException e = assertThrows(IOException.class, protocol::getResponse);
    assertThat(e).hasMessageThat().contains("Could not parse json work request correctly");
  }

  @Test
  public void getResponse_textInsteadOfResponse_throws() {
    JsonWorkerProtocol protocol = protocolReading("I'm a poisoned worker\n");

    IOException e = assertThrows(IOException.class, protocol::getResponse);
    assertThat(e).hasMessageThat().contains("Could not parse json work request correctly");
  }
}
