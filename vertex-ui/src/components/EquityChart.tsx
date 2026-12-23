import { useCallback, useEffect, useRef } from 'react';
import { Empty } from 'antd';
import dayjs from 'dayjs';

interface EquityChartProps {
  data: { time: number; equity: number }[];
  /** 数据不足时的占位文案（默认与策略回测面板原有文案一致） */
  emptyText?: string;
}

/**
 * 简易资金曲线图（纯 Canvas 绘制，不依赖第三方图表库）。
 * 策略回测、慢腿回测与合并回测共用，避免各自复制一份。
 */
export const EquityChart = ({ data, emptyText = '数据不足' }: EquityChartProps) => {
  const canvasRef = useRef<HTMLCanvasElement>(null);

  const draw = useCallback(() => {
    const canvas = canvasRef.current;
    if (!canvas || data.length < 2) return;

    const ctx = canvas.getContext('2d');
    if (!ctx) return;

    const dpr = window.devicePixelRatio || 1;
    const rect = canvas.getBoundingClientRect();
    canvas.width = rect.width * dpr;
    canvas.height = rect.height * dpr;
    ctx.scale(dpr, dpr);

    const width = rect.width;
    const height = rect.height;
    const padding = { top: 20, right: 20, bottom: 30, left: 60 };
    const chartW = width - padding.left - padding.right;
    const chartH = height - padding.top - padding.bottom;

    // 清空
    ctx.clearRect(0, 0, width, height);

    const equities = data.map((d) => Number(d.equity));
    const minE = Math.min(...equities) * 0.995;
    const maxE = Math.max(...equities) * 1.005;
    const rangeE = maxE - minE || 1;

    // 背景网格
    ctx.strokeStyle = '#f0f0f0';
    ctx.lineWidth = 1;
    for (let i = 0; i <= 4; i++) {
      const y = padding.top + (chartH / 4) * i;
      ctx.beginPath();
      ctx.moveTo(padding.left, y);
      ctx.lineTo(padding.left + chartW, y);
      ctx.stroke();

      // Y 轴标签
      const val = maxE - (rangeE / 4) * i;
      ctx.fillStyle = '#999';
      ctx.font = '11px sans-serif';
      ctx.textAlign = 'right';
      ctx.fillText(val.toFixed(0), padding.left - 6, y + 4);
    }

    // 绘制曲线
    const firstEquity = Number(data[0].equity);
    ctx.beginPath();
    ctx.strokeStyle = '#1890ff';
    ctx.lineWidth = 2;

    for (let i = 0; i < data.length; i++) {
      const x = padding.left + (i / (data.length - 1)) * chartW;
      const y = padding.top + ((maxE - equities[i]) / rangeE) * chartH;
      if (i === 0) ctx.moveTo(x, y);
      else ctx.lineTo(x, y);
    }
    ctx.stroke();

    // 填充区域
    const lastX = padding.left + chartW;
    const baseY = padding.top + ((maxE - firstEquity) / rangeE) * chartH;
    ctx.lineTo(lastX, padding.top + chartH);
    ctx.lineTo(padding.left, padding.top + chartH);
    ctx.closePath();
    ctx.fillStyle = 'rgba(24, 144, 255, 0.08)';
    ctx.fill();

    // X轴时间标签
    ctx.fillStyle = '#999';
    ctx.font = '10px sans-serif';
    ctx.textAlign = 'center';
    const step = Math.max(1, Math.floor(data.length / 5));
    for (let i = 0; i < data.length; i += step) {
      const x = padding.left + (i / (data.length - 1)) * chartW;
      const label = dayjs(Number(data[i].time)).format('MM-DD');
      ctx.fillText(label, x, height - 8);
    }

    // 基准线（初始资金）
    ctx.setLineDash([4, 4]);
    ctx.strokeStyle = '#faad14';
    ctx.lineWidth = 1;
    ctx.beginPath();
    ctx.moveTo(padding.left, baseY);
    ctx.lineTo(padding.left + chartW, baseY);
    ctx.stroke();
    ctx.setLineDash([]);
  }, [data]);

  useEffect(() => {
    draw();
    window.addEventListener('resize', draw);
    return () => window.removeEventListener('resize', draw);
  }, [draw]);

  if (data.length < 2) {
    return <Empty description={emptyText} />;
  }

  return (
    <canvas
      ref={canvasRef}
      style={{ width: '100%', height: 250, display: 'block' }}
    />
  );
};
