using System;
using System.Globalization;
using System.Windows.Data;

namespace DvPlayer.Services;

/// <summary>
/// 滑块左侧已选段的宽度：轨道宽度 × (Value - Minimum) / (Maximum - Minimum)。
/// 用于 AccentSlider 模板里那条显式的主题色高亮，避免依赖 RepeatButton 模板能否画出来。
/// </summary>
public sealed class SliderFillConverter : IMultiValueConverter
{
    public object Convert(object[] values, Type targetType, object parameter, CultureInfo culture)
    {
        if (values.Length < 4 ||
            !TryDouble(values[0], out var value) ||
            !TryDouble(values[1], out var minimum) ||
            !TryDouble(values[2], out var maximum) ||
            !TryDouble(values[3], out var trackWidth) ||
            trackWidth <= 0 || maximum <= minimum)
        {
            return 0.0;
        }

        var fraction = (value - minimum) / (maximum - minimum);
        return trackWidth * Math.Clamp(fraction, 0, 1);
    }

    public object[] ConvertBack(object value, Type[] targetTypes, object parameter,
        CultureInfo culture) => Array.Empty<object>();

    private static bool TryDouble(object? raw, out double result)
    {
        result = 0;
        return raw is not null &&
               double.TryParse(System.Convert.ToString(raw, CultureInfo.InvariantCulture),
                   NumberStyles.Any, CultureInfo.InvariantCulture, out result);
    }
}
