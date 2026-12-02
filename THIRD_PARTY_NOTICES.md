# Third-Party Notices

This project includes converted neural network weights derived from the following open-source component:

## OpenCV Zoo — YuNet (`face_detection_yunet_2023mar.onnx`)

- **Upstream Repository**: <https://github.com/opencv/opencv_zoo/tree/main/models/face_detection_yunet>
- **Original Authors**: Shiqi Yu (`libfacedetection`) & OpenCV Zoo Contributors
- **Upstream Artifact SHA-256**: `8F2383E4DD3CFBB4553EA8718107FC0423210DC964F9F4280604804ED2552FA4`
- **Modifications**:
  - Unused 5-point facial landmark regression heads (`bbox_head.multi_level_kps.*`) were stripped because only face counts and bounding boxes are needed for anti-peep protection.
  - The remaining 47 convolution layers (`50,854` weights and biases) were serialized into IEEE-754 half-precision (FP16) format at `app/src/main/resources/META-INF/antipeep/yunet_fp16.bin`.
- **License**: **MIT License**

```text
MIT License

Copyright (c) 2018-2023 Shiqi Yu & OpenCV Zoo Contributors

Permission is hereby granted, free of charge, to any person obtaining a copy
of this software and associated documentation files (the "Software"), to deal
in the Software without restriction, including without limitation the rights
to use, copy, modify, merge, publish, distribute, sublicense, and/or sell
copies of the Software, and to permit persons to whom the Software is
furnished to do so, subject to the following conditions:

The above copyright notice and this permission notice shall be included in all
copies or substantial portions of the Software.

THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR
IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY,
FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER
LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM,
OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE
SOFTWARE.
```
