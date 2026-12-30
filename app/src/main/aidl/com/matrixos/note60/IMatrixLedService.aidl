package com.matrixos.note60;

interface IMatrixLedService {
    boolean sendFrame(in int[] data);
    boolean setBrightness(int level);
    boolean turnOff();
    boolean isHalAvailable();
    boolean setXosPaused(boolean paused);
}
